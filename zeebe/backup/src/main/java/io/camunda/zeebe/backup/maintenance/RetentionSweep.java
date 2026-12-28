/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.log.BackupLogCoverage;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.HistoryLineage;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.ManifestCodec;
import io.camunda.zeebe.backup.segment.PositionRange;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.SnapshotArchive.ArchivedSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Blocking, offline maintenance for one partition. Run off actor threads. Callers must stop and
 * drain writers (including backup preparation, uploads and other maintenance) for this log before
 * starting a pass and keep them quiescent until it returns. Not safe for live maintenance.
 *
 * <p>Grace must cover listing delay and clock skew. Neither grace nor inventory checks fence
 * writers. After the last check, a writer could publish a snapshot requiring earlier log entries,
 * reuse a superseded snapshot or retry an abandoned upload. Every listing and manifest read
 * finishes before the first delete. Delete failures propagate. Once a snapshot manifest is gone,
 * later passes can reclaim only recognized snapshot filenames after grace. Other files may remain
 * indefinitely because the sweep can no longer distinguish them from unrelated objects.
 */
public final class RetentionSweep {
  private static final Logger LOG = LoggerFactory.getLogger(RetentionSweep.class);
  private static final int PAGE_SIZE = 1000;
  private static final Duration MIN_GRACE = Duration.ofMinutes(5);
  private final BackupStore backups;
  private final ObjectStore store;
  private final BackupLogView view;
  private final BackupLogCoverage coverage;
  private final InstantSource clock;
  private final Duration grace;

  public RetentionSweep(
      final BackupStore backups, final Duration grace, final InstantSource clock) {
    if (grace.compareTo(MIN_GRACE) < 0) {
      throw new IllegalArgumentException("Retention grace must be at least " + MIN_GRACE);
    }
    this.backups = backups;
    store = backups.objectStore();
    view = new BackupLogView(store);
    coverage = new BackupLogCoverage(store);
    this.grace = grace;
    this.clock = clock;
  }

  public Result sweep(final LogId logId) {
    return new Pass(logId, null).run(this::delete);
  }

  private void delete(final List<String> keys) {
    store.delete(keys);
    LOG.info(
        "Deleted {} objects in [{} .. {}]",
        keys.size(),
        keys.stream().min(ObjectStore::compareKeysUtf8).orElseThrow(),
        keys.stream().max(ObjectStore::compareKeysUtf8).orElseThrow());
  }

  /** Read-only. A projection cannot authorize deletion in a bucket with manifest writers. */
  Plan plan(final Projection catalog) {
    final var batches = new ArrayList<List<String>>();
    final var result =
        new Pass(catalog.logId(), catalog).run(keys -> batches.add(List.copyOf(keys)));
    return new Plan(result, List.copyOf(batches));
  }

  record Plan(Result result, List<List<String>> batches) {}

  /**
   * A nonempty {@code brokenBackups} means the whole pass skipped deletion. Alert on this result:
   * missing manifests or log gaps must be investigated before discarding potential recovery data.
   * An observed snapshot publication invalidates the plan and returns zero deletions with a
   * warning.
   */
  public record Result(
      int segments,
      int snapshots,
      int incompleteUploads,
      int histories,
      List<BackupIdentifier> brokenBackups) {}

  private record Replay(UUID history, Optional<String> snapshot, OptionalLong firstPosition) {}

  private final class Pass {
    private final LogId logId;
    private final Instant cutoff;
    private final Map<UUID, HistoryManifest> histories = new HashMap<>();
    private final Set<UUID> live = new HashSet<>();
    private final Set<UUID> recent = new HashSet<>();
    private final SnapshotInventory inventory;
    private final Set<String> retained = new HashSet<>();
    private final List<BackupIdentifier> broken = new ArrayList<>();
    private final List<String> segments = new ArrayList<>();
    private final List<String> snapshotManifests = new ArrayList<>();
    private final List<String> snapshotFiles = new ArrayList<>();
    private final Map<Replay, PositionRange> verified = new HashMap<>();
    private final Map<UUID, Long> starts = new HashMap<>();
    private final Map<UUID, Predicate<SnapshotManifest>> onLineage = new HashMap<>();
    private final @Nullable Projection catalog;
    private long oldestNeededIndex = Long.MAX_VALUE;
    private long legacyStart = Long.MAX_VALUE;

    Pass(final LogId logId, final @Nullable Projection catalog) {
      this.logId = logId;
      this.catalog = catalog;
      cutoff = clock.instant().minus(grace);
      inventory = new SnapshotInventory(store, logId, cutoff);
    }

    Result run(final Consumer<List<String>> batch) {
      final var statuses =
          catalog == null
              ? backups
                  .list(
                      new BackupIdentifierWildcardImpl(
                          Optional.empty(),
                          Optional.of(logId.partitionId()),
                          CheckpointPattern.any()))
                  .join()
              : List.<BackupStatus>of();
      final var historyPrefix = LogId.historiesPrefix(logId.clusterId(), logId.tenantId());
      scan(historyPrefix, this::loadHistory);
      scan(logId.snapshotManifestsPrefix(), inventory::loadManifest);
      statuses.forEach(this::retain);
      if (catalog != null) {
        if (histories.size() != 1
            || !(histories.get(catalog.history()) instanceof HistoryManifest.Root)) {
          throw new IllegalStateException("Catalog retention requires a single streaming root");
        }
        oldestNeededIndex = catalog.lastConfirmed().requiredSegmentEnd();
        for (final var entry : catalog.live()) {
          oldestNeededIndex = Math.min(oldestNeededIndex, entry.requiredSegmentEnd());
          retainCompleted(entry.id(), entry.descriptor(), catalog.history());
        }
      }
      if (!broken.isEmpty()) {
        LOG.error(
            "Skipping retention for {}: missing snapshot or log coverage for {}", logId, broken);
        return new Result(0, 0, 0, 0, List.copyOf(broken));
      }
      final var active = HistoryManifest.latest(histories.values());
      if (active.isPresent()) {
        final UUID current = active.get().historyId();
        resolveLineage(current, live::add);
        planSnapshots(inventory.newestFirst(), current);
        for (final var id : histories.keySet()) {
          scan(logId.segmentsPrefix(id), object -> planSegment(id, object));
        }
      }
      final var dead = active.map(this::deadHistories).orElseGet(List::of);
      scan(logId.snapshotDataPrefix(), inventory::collectData);
      int incomplete = 0;
      for (final var upload : inventory.unlisted().entrySet()) {
        final var id = upload.getKey();
        final var files = upload.getValue();
        final boolean expired =
            !files.isEmpty()
                && !retained.contains(id)
                && scan(logId.snapshotPrefix(id), object -> !object.lastModified().isAfter(cutoff));
        // Check after the data recheck, even if a file is fresh. A newly published snapshot
        // can need earlier log entries than every snapshot in the original listing.
        if (store.head(logId.snapshotManifestKey(id)).isPresent()) {
          LOG.warn("Skipping retention for {}: snapshot {} appeared during inventory", logId, id);
          return new Result(0, 0, 0, 0, List.of());
        }
        if (expired
            && (catalog == null
                || Objects.requireNonNull(SnapshotInventory.parseId(id)).getIndex()
                    < catalog.lastConfirmed().snapshotIndex())) {
          snapshotFiles.addAll(files);
          incomplete++;
        }
      }
      final var result =
          new Result(segments.size(), snapshotManifests.size(), incomplete, dead.size(), List.of());
      // A store may reorder or partially apply a batch. Never mix markers and their data.
      for (final var keys : List.of(snapshotManifests, snapshotFiles, segments)) {
        if (!keys.isEmpty()) {
          batch.accept(keys);
        }
      }
      for (final var history : dead) {
        batch.accept(List.of(history));
      }
      LOG.info("Retention for {}: {}", logId, result);
      return result;
    }

    private void retain(final BackupStatus status) {
      // S3 can report a persisted COMPLETED manifest as FAILED until replication recovers.
      // The store exposes no distinction from a terminal failure, so protect either descriptor.
      if (status.statusCode() == BackupStatusCode.DELETED
          || status.statusCode() == BackupStatusCode.DOES_NOT_EXIST
          || (status.statusCode() == BackupStatusCode.FAILED && status.descriptor().isEmpty())) {
        return;
      }
      final var descriptor = status.descriptor().orElseThrow();
      final var history = descriptor.historyId();
      if (history.isPresent()
          && (!descriptor.clusterId().orElseThrow().equals(logId.clusterId())
              || !descriptor.tenantId().orElseThrow().equals(logId.tenantId()))) {
        return;
      }
      if (status.statusCode() == BackupStatusCode.IN_PROGRESS) {
        // Initial streaming manifests may not yet be stamped with their history.
        if (history.isEmpty()) {
          live.addAll(histories.keySet());
        } else {
          resolveLineage(history.get(), live::add);
        }
        protectPending(descriptor);
        return;
      }
      if (history.isEmpty()) {
        // Range metadata is asynchronous. Even before the first streaming backup is published,
        // its bridge from a retained legacy checkpoint may already be in the store.
        // Restore appends at the next index. The object holding the checkpoint may also hold
        // recordless Raft entries before the next record, invisible in the position range.
        legacyStart = Math.min(legacyStart, descriptor.checkpointPosition());
        return;
      }
      retainCompleted(status.id(), descriptor, history.get());
    }

    private void retainCompleted(
        final BackupIdentifier backupId, final BackupDescriptor descriptor, final UUID id) {
      if (!histories.containsKey(id)) {
        throw new IllegalStateException(
            "Missing history manifest: " + logId.historyManifestKey(id));
      }
      descriptor.snapshotId().ifPresent(retained::add);
      try {
        if (!resolve(descriptor, id)) {
          broken.add(backupId);
        }
      } catch (final BackupLogException e) {
        if (e.isStoreFailure()) {
          throw e;
        }
        broken.add(backupId);
      }
    }

    private void protectPending(final BackupDescriptor descriptor) {
      // Before preparation finishes the selected snapshot and first position can both be unknown.
      oldestNeededIndex = 1;
      if (descriptor.snapshotId().isPresent()) {
        retained.add(descriptor.snapshotId().get());
      } else {
        inventory.complete().stream()
            .map(ArchivedSnapshot::manifest)
            .filter(s -> s.isBefore(descriptor.checkpointPosition()))
            .map(SnapshotManifest::snapshotId)
            .forEach(retained::add);
      }
    }

    private boolean resolve(final BackupDescriptor descriptor, final UUID id) {
      // Backups often reuse the same snapshot for hours. Only reuse coverage inside the
      // verified position range: an earlier checkpoint can precede the first record.
      final var replay = new Replay(id, descriptor.snapshotId(), descriptor.firstLogPosition());
      final long checkpoint = descriptor.checkpointPosition();
      final var snapshot =
          descriptor
              .snapshotId()
              .map(inventory::get)
              .map(ArchivedSnapshot::manifest)
              .filter(s -> s.isBefore(checkpoint) && onLineage(id).test(s));
      if (descriptor.snapshotId().isPresent() && snapshot.isEmpty()) {
        return false;
      }
      final var previous = verified.get(replay);
      if (previous != null && checkpoint <= previous.last()) {
        return previous.contains(checkpoint);
      }
      long from = 1;
      if (snapshot.isPresent()) {
        from = snapshot.get().index() + 1;
        final long position =
            Math.min(
                descriptor.firstLogPosition().orElse(Long.MAX_VALUE),
                retainExportStart(snapshot.get()));
        if (from > 1 && position < Long.MAX_VALUE) {
          from = view.streamStartTowardPosition(logId, id, position, from);
        }
      }
      starts.merge(id, from, Math::min);
      final var range =
          coverage.coverageThrough(
              logId, resolveLineage(id, live::add), histories, from, checkpoint);
      range.ifPresent(positions -> verified.put(replay, positions));
      return range.isPresent();
    }

    private Predicate<SnapshotManifest> onLineage(final UUID id) {
      return onLineage.computeIfAbsent(id, history -> view.snapshotsOnLineage(logId, history));
    }

    private long retainExportStart(final SnapshotManifest snapshot) {
      final long exported = snapshot.minExportedPosition();
      if (exported == 0) {
        // Coverage from index one includes any recordless entries before position one.
        oldestNeededIndex = 1;
      }
      return exported >= 0 && exported < Long.MAX_VALUE ? exported + 1 : Long.MAX_VALUE;
    }

    private void planSnapshots(final List<ArchivedSnapshot> complete, final UUID current) {
      final boolean hasAnchor = retainActiveSnapshots(complete, current);
      for (final var snapshot : complete) {
        final var manifest = snapshot.manifest();
        if (retained.contains(manifest.snapshotId())
            || snapshot.lastModified().isAfter(cutoff)
            || (catalog != null && manifest.index() >= catalog.lastConfirmed().snapshotIndex())) {
          continue;
        }
        if (hasAnchor
            || manifest
                .historyId()
                .filter(id -> !live.contains(id) && !recent.contains(id))
                .isPresent()) {
          // Archive.delete also deletes unknown siblings. Only delete the files named here.
          snapshotManifests.add(logId.snapshotManifestKey(manifest.snapshotId()));
          final var prefix = logId.snapshotPrefix(manifest.snapshotId());
          manifest.files().forEach(file -> snapshotFiles.add(prefix + file.name()));
        }
      }
    }

    private boolean retainActiveSnapshots(
        final List<ArchivedSnapshot> complete, final UUID current) {
      final var active = onLineage(current);
      long position = legacyStart;
      long tailStart = Long.MAX_VALUE;
      boolean hasAnchor = false;
      // Only current-history or untagged snapshots are selectable by the coordinator. A fresh
      // upload can have a lower index than the first aged candidate and still need older log.
      for (final var snapshot : complete) {
        final var manifest = snapshot.manifest();
        if (!active.test(manifest)) {
          continue;
        }
        final boolean selectable = manifest.historyId().orElse(current).equals(current);
        if (!snapshot.lastModified().isAfter(cutoff)) {
          if (hasAnchor || !selectable) {
            continue;
          }
          retained.add(manifest.snapshotId());
          hasAnchor = true;
        }
        starts.merge(current, manifest.index() + 1, Math::min);
        position = Math.min(position, retainExportStart(manifest));
        if (selectable) {
          tailStart = Math.min(tailStart, manifest.index() + 1);
          // A backup can advertise the processed or exported position itself, not just the
          // first unexported record.
          position =
              Math.min(position, StreamingBackupCoordinator.computeFirstLogPosition(manifest));
        }
      }
      if (hasAnchor) {
        retainLog(current, position);
        // Preparation sees whole child objects. Restore reads pre-fork records from the parent.
        if (oldestNeededIndex > 1
            && position > 1
            && histories.get(current) instanceof final HistoryManifest.Fork fork
            && fork.forkIndex() > 0
            && fork.forkPosition() > 0) {
          final long advertised = coverage.earliestTailPosition(logId, current, tailStart);
          if (advertised < position && advertised <= fork.forkPosition()) {
            oldestNeededIndex = Math.min(oldestNeededIndex, rewind(current, advertised, tailStart));
          }
        }
      } else {
        oldestNeededIndex = 1;
      }
      return hasAnchor;
    }

    private void retainLog(final UUID current, final long activeStart) {
      if (legacyStart != Long.MAX_VALUE) {
        // Restore compares the legacy journal with each retained lineage from its first fork,
        // including recordless entries before the legacy checkpoint.
        for (final var id : live) {
          if (histories.get(id) instanceof final HistoryManifest.Fork fork
              && fork.forkIndex() < oldestNeededIndex) {
            oldestNeededIndex = fork.forkIndex() + 1;
          }
        }
      }
      for (final var entry : starts.entrySet()) {
        if (oldestNeededIndex == 1) {
          return;
        }
        final UUID history = entry.getKey();
        final long position = history.equals(current) ? activeStart : legacyStart;
        oldestNeededIndex =
            Math.min(oldestNeededIndex, rewind(history, position, entry.getValue()));
      }
    }

    private long rewind(final UUID id, final long position, final long from) {
      if (position == Long.MAX_VALUE || from == 1) {
        return from;
      }
      try {
        return view.streamStartTowardPosition(logId, id, position, from);
      } catch (final BackupLogException e) {
        if (e.isStoreFailure()) {
          throw e;
        }
        // A pending tail or a discontinuous legacy range cannot prove earlier objects obsolete.
        return 1;
      }
    }

    private boolean loadHistory(final StoredObject object) {
      final var key = object.key();
      final int slash = key.lastIndexOf('/');
      if (!key.endsWith("/" + logId.partitionId() + ".json") || slash < 36) {
        return true;
      }
      final UUID id;
      try {
        id = UUID.fromString(key.substring(slash - 36, slash));
      } catch (final IllegalArgumentException ignored) {
        return true;
      }
      if (!logId.historyManifestKey(id).equals(key)) {
        return true;
      }
      try {
        final var manifest =
            HistoryManifest.fromJson(
                store.getRange(key, 0, ManifestCodec.MAX_JSON_BYTES + 1).orElseThrow());
        if (!id.equals(manifest.historyId()) || manifest.partitionId() != logId.partitionId()) {
          throw new IllegalStateException("History manifest does not match " + key);
        }
        histories.put(id, manifest);
        if (object.lastModified().isAfter(cutoff)) {
          recent.add(id);
        }
      } catch (final IOException e) {
        throw new UncheckedIOException("Cannot load " + key, e);
      }
      return true;
    }

    // Visit every ancestor, including forks that contribute no indices to the resolved stretches.
    private HistoryLineage resolveLineage(final UUID id, final Consumer<UUID> visit) {
      try {
        return HistoryLineage.resolve(
            id,
            logId.partitionId(),
            Long.MAX_VALUE,
            (history, partition) -> {
              visit.accept(history);
              return histories.get(history);
            });
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private boolean planSegment(final UUID id, final StoredObject object) {
      final var key = BackupSegmentKey.tryParse(object.key());
      if (key.isEmpty()) {
        return true;
      }
      if (live.contains(id) && key.get().lastIndex() >= oldestNeededIndex) {
        return false;
      }
      if (object.lastModified().isAfter(cutoff)) {
        recent.add(id);
      } else {
        segments.add(object.key());
      }
      return true;
    }

    private List<String> deadHistories(final HistoryManifest active) {
      recent.forEach(id -> resolveLineage(id, live::add));
      // Resolution walks to the root. Move even shared ancestors behind their children
      // so an interrupted delete never leaves a dangling parent reference.
      final var childrenFirst = new LinkedHashSet<UUID>();
      for (final var id : histories.keySet()) {
        if (!live.contains(id) && !childrenFirst.contains(id)) {
          resolveLineage(id, childrenFirst::addLast);
        }
      }
      childrenFirst.removeAll(live);
      // Every prefix of the deletion plan must elect the same leaf. Even a dead parent
      // could win between deleting its last child and deleting the parent itself.
      final var children = new HashMap<UUID, Integer>();
      for (final var history : histories.values()) {
        if (history instanceof final HistoryManifest.Fork fork) {
          children.merge(fork.parentHistoryId(), 1, Integer::sum);
        }
      }
      final var dead = new ArrayList<String>();
      for (final var id : childrenFirst) {
        if (children.getOrDefault(id, 0) > 0) {
          continue;
        }
        if (histories.get(id) instanceof final HistoryManifest.Fork fork) {
          final var parent = Objects.requireNonNull(histories.get(fork.parentHistoryId()));
          final int siblings = Objects.requireNonNull(children.get(parent.historyId())) - 1;
          if (siblings == 0
              && HistoryManifest.latest(List.of(active, parent)).orElseThrow().equals(parent)) {
            continue;
          }
          children.put(parent.historyId(), siblings);
        }
        dead.add(logId.historyManifestKey(id));
      }
      return dead;
    }

    private boolean scan(final String prefix, final Predicate<StoredObject> visit) {
      String cursor = null;
      while (true) {
        final var page = store.list(prefix, cursor, PAGE_SIZE);
        for (final var object : page) {
          if (!visit.test(object)) {
            return false;
          }
        }
        if (page.size() < PAGE_SIZE) {
          return true;
        }
        cursor = page.getLast().key();
      }
    }
  }
}
