/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BoundedVirtualThreadExecutor;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.log.BackupLogView.UploadedSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.PositionRange;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.util.VersionUtil;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * Prepares lightweight manifest-only streaming backups without forcing a local RocksDB snapshot or
 * copying segment or snapshot files under {@code contents/}.
 *
 * <p>For each backup, {@link #startPrepare(BackupIdentifier, BackupDescriptor)}:
 *
 * <ol>
 *   <li>Waits until Raft commits the checkpoint position and takes that commit index as target.
 *   <li>For a checkpoint with a snapshot ID, resolves its reservation or pins a replacement.
 *       Flushes the required log through the target index with {@link LogFlusher}, which coalesces
 *       concurrent flushes.
 *   <li>Proves with {@link BackupLogView} which uploaded segments cover the log without a gap, and
 *       uploads the reserved snapshot through {@link SnapshotUploader}. Without a reservation,
 *       selects a recent eligible archive or uploads an eligible local snapshot.
 *   <li>Determines whether the uploaded log continues the previous backup without a gap, collects
 *       every object the backup depends on, and awaits their replication.
 *   <li>Returns a {@link Backup} with empty file sets whose descriptor names the snapshot, the
 *       first log position the backup covers, and the history, cluster, and tenant.
 * </ol>
 *
 * <p>The blocking steps run on the worker executor, which also probes segment tails in parallel for
 * {@link BackupLogView}.
 */
public final class StreamingBackupCoordinator {

  /**
   * Orders local snapshots like archived snapshot manifests, newest first: positions are compared
   * numerically, as the snapshot ID compares them as strings.
   */
  private static final Comparator<PersistedSnapshot> NEWEST_LOCAL_FIRST =
      Comparator.comparingLong(PersistedSnapshot::getIndex)
          .thenComparingLong(snapshot -> snapshot.getMetadata().processedPosition())
          .thenComparingLong(snapshot -> snapshot.getMetadata().minExportedPosition())
          .thenComparingLong(PersistedSnapshot::getTerm)
          .thenComparingLong(snapshot -> snapshot.getMetadata().maxExportedPosition())
          .thenComparingLong(snapshot -> snapshot.getMetadata().lastFollowupEventPosition())
          .thenComparing(PersistedSnapshot::getId)
          .reversed();

  private static final int MAX_CACHED_SEGMENTS = 1_000;

  private final int partitionId;
  private final ObjectStore objectStore;
  private final BackupLogView backupLogView;
  private final SnapshotArchive snapshotArchive;
  private final PersistedSnapshotStore snapshotStore;
  private final HistorySupplier historySupplier;
  private final UploadProgress uploadProgress;
  private final CommitAwaiter commitAwaiter;
  private final LogFlusher logFlusher;
  private final @Nullable SnapshotUploader snapshotUploader;
  private final Executor workerExecutor;

  private final Object replicatedLock = new Object();
  private @Nullable ReplicatedInterval lastReplicatedInterval;
  private volatile List<UploadedSegment> replicatedSegments = List.of();

  /**
   * Creates a coordinator that treats {@code commitIndexSupplier}'s current commit index as already
   * covering every checkpoint position, instead of waiting for Raft to commit it. Callers must only
   * prepare backups of checkpoints committed at or below that index, as tests do.
   */
  StreamingBackupCoordinator(
      final int partitionId,
      final ObjectStore objectStore,
      final SnapshotArchive snapshotArchive,
      final PersistedSnapshotStore snapshotStore,
      final HistorySupplier historySupplier,
      final UploadProgress uploadProgress,
      final LongSupplier commitIndexSupplier,
      final LogFlusher logFlusher,
      final @Nullable SnapshotUploader snapshotUploader,
      final Executor workerExecutor) {
    this(
        partitionId,
        objectStore,
        snapshotArchive,
        snapshotStore,
        historySupplier,
        uploadProgress,
        checkpointPosition ->
            CompletableFuture.completedFuture(Math.max(0L, commitIndexSupplier.getAsLong())),
        logFlusher,
        snapshotUploader,
        workerExecutor);
  }

  /**
   * @param snapshotUploader uploads reserved local snapshots and fills in for missing archives
   * @param workerExecutor runs the blocking preparation steps and probes segment tails; a {@link
   *     BoundedVirtualThreadExecutor} bounds both together
   */
  public StreamingBackupCoordinator(
      final int partitionId,
      final ObjectStore objectStore,
      final SnapshotArchive snapshotArchive,
      final PersistedSnapshotStore snapshotStore,
      final HistorySupplier historySupplier,
      final UploadProgress uploadProgress,
      final CommitAwaiter commitAwaiter,
      final LogFlusher logFlusher,
      final @Nullable SnapshotUploader snapshotUploader,
      final Executor workerExecutor) {
    this.partitionId = partitionId;
    this.objectStore = Objects.requireNonNull(objectStore, "objectStore");
    this.snapshotArchive = Objects.requireNonNull(snapshotArchive, "snapshotArchive");
    this.snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.uploadProgress = Objects.requireNonNull(uploadProgress, "uploadProgress");
    this.commitAwaiter = Objects.requireNonNull(commitAwaiter, "commitAwaiter");
    this.logFlusher = Objects.requireNonNull(logFlusher, "logFlusher");
    this.snapshotUploader = snapshotUploader;
    this.workerExecutor = Objects.requireNonNull(workerExecutor, "workerExecutor");
    backupLogView = new BackupLogView(objectStore, workerExecutor);
  }

  /** Prepares a backup; see {@link #startPrepare(BackupIdentifier, BackupDescriptor)}. */
  public CompletableFuture<PreparedBackup> prepare(
      final BackupIdentifier backupId, final BackupDescriptor descriptor) {
    return startPrepare(backupId, descriptor).result();
  }

  /**
   * Starts a one-shot asynchronous preparation for {@code backupId}, returning a {@link
   * PrepareHandle} whose {@link PrepareHandle#cancel()} stops it and whose {@link
   * PrepareHandle#workerExited()} settles once its log flush and worker have exited.
   *
   * <p>{@code descriptor.firstLogPosition()} is not the backup's own first log position: as {@code
   * CheckpointCreateProcessor} creates the descriptor with {@link
   * BackupDescriptorImpl#from(io.camunda.zeebe.protocol.record.Record, long, int)}, it holds the
   * checkpoint position of the previous confirmed backup, or a non-positive value if there is none.
   * The prepared backup's descriptor carries its own first log position instead.
   */
  public PrepareHandle startPrepare(
      final BackupIdentifier backupId, final BackupDescriptor descriptor) {
    final var preparation =
        new Preparation(
            Objects.requireNonNull(backupId, "backupId"),
            Objects.requireNonNull(descriptor, "descriptor"));
    preparation.start();
    return preparation;
  }

  /**
   * Computes a streaming backup's standalone {@code firstLogPosition}: the earliest position its
   * snapshot's processing and exporters need, or {@code 1} if there is no snapshot, the snapshot
   * has index {@code 0}, or it records no exported position ({@code minExportedPosition} {@code
   * 0}), so its exporters may need the log from the start.
   */
  public static long computeFirstLogPosition(final @Nullable SnapshotManifest snapshot) {
    if (snapshot == null || snapshot.index() <= 0L || snapshot.minExportedPosition() == 0L) {
      return 1L;
    }
    final long processed = snapshot.processedPosition();
    final long minExported = snapshot.minExportedPosition();
    if (minExported > 0L && processed > 0L) {
      return Math.min(processed, minExported);
    }
    return processed > 0L ? processed : 1L;
  }

  /**
   * Computes {@code firstLogPosition} from the snapshot and the first record position of the
   * retained tail after it. Upload progress can cap a snapshot's index below its processed and
   * exported positions, so the tail may start before them; the earlier of both is covered.
   */
  static long computeFirstLogPosition(
      final @Nullable SnapshotManifest snapshot, final OptionalLong retainedTailFirstPosition) {
    final long fromSnapshot = computeFirstLogPosition(snapshot);
    if (retainedTailFirstPosition.isEmpty() || retainedTailFirstPosition.getAsLong() <= 0L) {
      return fromSnapshot;
    }
    return Math.min(fromSnapshot, retainedTailFirstPosition.getAsLong());
  }

  private PreparedBackup prepareOnWorker(
      final BackupIdentifier backupId,
      final BackupDescriptor descriptor,
      final long targetIndex,
      final UploadResult uploadResult,
      final @Nullable PersistedSnapshot reserved) {
    final HistoryInfo history =
        historySupplier
            .current()
            .filter(ignored -> !(uploadResult instanceof UploadResult.Deferred))
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Cannot take streaming backup %s: cluster identity is not yet available"
                            .formatted(backupId)));
    final UploadedPosition uploaded =
        uploadProgress
            .verified()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Cannot take streaming backup %s: no uploaded log position recorded"
                            .formatted(backupId)));
    final long checkpointPosition = descriptor.checkpointPosition();
    if (!uploaded.historyId().equals(history.historyId().toString())) {
      throw new IllegalStateException(
          "Uploaded history '%s' does not match active history '%s' for backup %s"
              .formatted(uploaded.historyId(), history.historyId(), backupId));
    }
    if (checkpointPosition > 0L
        && (uploaded.position().isEmpty()
            || uploaded.position().getAsLong() < checkpointPosition)) {
      throw new IllegalStateException(
          "Uploaded log position %s has not reached checkpoint position %d for backup %s"
              .formatted(uploaded.position(), checkpointPosition, backupId));
    }

    final UUID historyId = history.historyId();
    final var logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
    final long requiredIndex = Math.max(1L, targetIndex);
    // A continuous log can include an old checkpoint whose backup exists only in another store.
    final long previousBackupPosition =
        descriptor.firstLogPosition().orElse(-1L) == uploadResult.confirmedBackupPosition()
            ? uploadResult.confirmedBackupPosition()
            : CheckpointRecord.NOT_CONTIGUOUS;
    final var tail = new UploadedTail(logId, historyId, requiredIndex);
    final var eligible = new EligibleSnapshots(logId, historyId, checkpointPosition, requiredIndex);
    final @Nullable SnapshotManifest snapshot;
    final long standaloneStartIndex;
    if (reserved != null) {
      snapshot = uploadReservedSnapshot(reserved, eligible);
      standaloneStartIndex = replayStart(reserved);
    } else {
      snapshot = selectOrUploadSnapshot(logId, tail, eligible);
      standaloneStartIndex = snapshot != null ? Math.max(1L, snapshot.index() + 1L) : 1L;
    }
    if (!tail.coversFrom(standaloneStartIndex)) {
      throw new SnapshotNotFoundException(
          missingLogCoverageMessage(
              logId,
              historyId,
              backupId,
              checkpointPosition,
              snapshot,
              standaloneStartIndex,
              requiredIndex));
    }

    if (reserved != null
        && reserved.getMetadata().minExportedPosition() == 0L
        && tail.earliestCoveredPosition().orElse(-1L) != 1L) {
      final var earliest = tail.earliestCoveredPosition();
      throw new IllegalStateException(
          "Snapshot %s for backup %s has unknown exporter progress and requires record position 1, but uploaded segments from index %d start at record position %s (earlier log history is not backfilled once uploads exist)"
              .formatted(
                  reserved.getId(),
                  backupId,
                  tail.coveredStart(),
                  earliest.isPresent() ? earliest.getAsLong() : "<none>"));
    }

    final ContiguityAndSegments resolved =
        resolveContiguityAndSegments(
            tail,
            standaloneStartIndex,
            requiredIndex,
            previousBackupPosition,
            uploaded.contiguous(),
            replicatedIntervalFor(historyId));
    final long firstLogPosition =
        firstLogPositionCoveredByUploadedLog(backupId, snapshot, tail, standaloneStartIndex);

    final var dependencyKeys = new LinkedHashSet<String>();
    dependencyKeys.add(logId.historyManifestKey(historyId));
    if (snapshot != null) {
      dependencyKeys.addAll(SnapshotArchive.objectKeys(logId, snapshot));
    }
    dependencyKeys.addAll(resolved.segmentKeys());
    if (tail.earliestCoveredPosition().isPresent()) {
      // a lagging exporter makes the backup cover records before the standalone tail
      dependencyKeys.addAll(
          tail.segmentKeysSincePositionOrIndex(firstLogPosition, standaloneStartIndex));
    }

    // restoring reads the active history's manifest, which snapshotless or tagged backups have not
    // read so far, so a missing or corrupt one must fail the backup rather than its restore
    backupLogView.resolveLineage(logId, historyId, requiredIndex);
    tail.awaitReplication(dependencyKeys);
    recordReplicatedInterval(
        new ReplicatedInterval(
            historyId,
            resolved.replicatedFromIndex(),
            requiredIndex,
            checkpointPosition,
            checkpointPosition));

    final var lightweightDescriptor =
        new BackupDescriptorImpl(
            Optional.ofNullable(snapshot).map(SnapshotManifest::snapshotId),
            OptionalLong.of(firstLogPosition),
            checkpointPosition,
            descriptor.numberOfPartitions(),
            VersionUtil.getVersion(),
            descriptor.checkpointTimestamp(),
            descriptor.checkpointType(),
            Optional.of(historyId),
            Optional.of(history.clusterId()),
            Optional.of(history.tenantId()));
    final Backup backup =
        new BackupImpl(
            backupId,
            lightweightDescriptor,
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));
    return new PreparedBackup(
        backup,
        firstLogPosition,
        resolved.contiguous() ? previousBackupPosition : CheckpointRecord.NOT_CONTIGUOUS);
  }

  private String missingLogCoverageMessage(
      final LogId logId,
      final UUID historyId,
      final BackupIdentifier backupId,
      final long checkpointPosition,
      final @Nullable SnapshotManifest snapshot,
      final long standaloneStartIndex,
      final long requiredIndex) {
    final var coveredSuffix =
        backupLogView.segmentsCoveringBackTo(logId, historyId, requiredIndex, 0L);
    final var storeCoverage =
        coveredSuffix.isEmpty()
            ? "nothing uploaded covers required end index %d".formatted(requiredIndex)
            : "uploaded suffix covers indices %d through %d"
                .formatted(coveredSuffix.getFirst().footer().indices().first(), requiredIndex);
    if (snapshot == null) {
      return ("Uploaded log for backup %s (checkpoint position %d) does not cover required indices %d through %d without a snapshot (%s; earlier log history is not backfilled once uploads exist)")
          .formatted(
              backupId, checkpointPosition, standaloneStartIndex, requiredIndex, storeCoverage);
    }
    if (snapshot.minExportedPosition() == 0L && snapshot.processedPosition() != 0L) {
      return ("Uploaded log for backup %s (checkpoint position %d) does not cover required indices %d through %d: snapshot %s has unknown exporter progress and requires full log history from index 1 (%s; earlier log history is not backfilled once uploads exist)")
          .formatted(
              backupId,
              checkpointPosition,
              standaloneStartIndex,
              requiredIndex,
              snapshot.snapshotId(),
              storeCoverage);
    }
    return ("Uploaded log for backup %s (checkpoint position %d) does not cover required indices %d through %d needed by snapshot %s (%s; earlier log history is not backfilled once uploads exist)")
        .formatted(
            backupId,
            checkpointPosition,
            standaloneStartIndex,
            requiredIndex,
            snapshot.snapshotId(),
            storeCoverage);
  }

  private static long replayStart(final PersistedSnapshot snapshot) {
    // The broker can reuse an old index before it knows exporter progress. Only a snapshot
    // taken before any record was processed can safely omit a recordless prefix.
    final var metadata = snapshot.getMetadata();
    return metadata.minExportedPosition() == 0L && metadata.processedPosition() != 0L
        ? 1L
        : Math.max(1L, snapshot.getIndex() + 1L);
  }

  private SnapshotManifest uploadReservedSnapshot(
      final PersistedSnapshot reserved, final EligibleSnapshots eligible) {
    // uploadNow holds its own reservation, even if this preparation is cancelled.
    final var manifest =
        Objects.requireNonNull(await(Objects.requireNonNull(snapshotUploader).uploadNow(reserved)));
    // uploadNow can reuse a manifest by ID. Restore checks these fields against the local files.
    final var metadata = reserved.getMetadata();
    if (manifest.index() != reserved.getIndex()
        || manifest.processedPosition() != metadata.processedPosition()
        || manifest.lastFollowupEventPosition() != metadata.lastFollowupEventPosition()
        || manifest.minExportedPosition() != metadata.minExportedPosition()
        || manifest.maxExportedPosition() != metadata.maxExportedPosition()
        || !eligible.test(manifest)) {
      throw new SnapshotNotFoundException(
          "Reserved snapshot %s cannot back checkpoint at position %d"
              .formatted(reserved.getId(), eligible.checkpointPosition));
    }
    return manifest;
  }

  /**
   * Selects a snapshot preceding the checkpoint whose log tail through the required index is
   * covered: the uploader's last snapshot, the newest archived one, or else the newest local one,
   * uploaded on demand. Returns {@code null} if the partition has no snapshot at all, so the log
   * must be covered from index 1.
   *
   * @throws SnapshotNotFoundException if local snapshots exist but none can back the backup, as one
   *     of them may hold state the log never held, such as a scaled up partition's bootstrap
   *     snapshot
   */
  private @Nullable SnapshotManifest selectOrUploadSnapshot(
      final LogId logId, final UploadedTail tail, final EligibleSnapshots eligible) {
    final var uploader = snapshotUploader;
    final Optional<SnapshotManifest> lastArchived =
        uploader == null ? Optional.empty() : uploader.lastArchivedSnapshot().filter(eligible);
    if (lastArchived.isPresent()
        && tail.coversTailOf(lastArchived.get().index())
        && snapshotArchive
            .getManifest(logId, lastArchived.get().snapshotId())
            .equals(lastArchived)) {
      // Retention may have swept the exporter's log even if the standalone tail is intact.
      final var snapshot = lastArchived.get();
      tail.extendUntilPosition(computeFirstLogPosition(snapshot));
      if (tail.coversExporters(snapshot)) {
        return snapshot;
      }
    }

    // older snapshots have longer tails, so if the newest one's is not covered, neither are theirs
    final Optional<SnapshotManifest> newestArchived =
        snapshotArchive.newestComplete(logId, eligible);
    if (newestArchived.isPresent() && tail.coversTailOf(newestArchived.get().index())) {
      return newestArchived.get();
    }

    // even a log covered from index 1 needs a local snapshot uploaded, as a partition created by
    // scaling up starts from a bootstrap snapshot holding state its log does not
    final List<PersistedSnapshot> localSnapshots =
        localSnapshots(Objects.requireNonNull(await(snapshotStore.getAvailableSnapshots())));
    if (uploader != null) {
      final List<PersistedSnapshot> candidates =
          localSnapshots.stream()
              .filter(
                  local ->
                      isLocalSnapshotBefore(local, eligible.checkpointPosition, tail.requiredIndex))
              .filter(local -> tail.coversTailOf(local.getIndex()))
              .sorted(NEWEST_LOCAL_FIRST)
              .toList();
      for (final PersistedSnapshot local : candidates) {
        final @Nullable SnapshotManifest manifest;
        try {
          manifest = await(uploader.uploadNow(local));
        } catch (final SnapshotNotFoundException purged) {
          continue;
        }
        // an already archived manifest of the same snapshot may have been written for another
        // history
        if (manifest != null && eligible.test(manifest) && tail.coversTailOf(manifest.index())) {
          return manifest;
        }
      }
    }
    if (!localSnapshots.isEmpty()) {
      throw new SnapshotNotFoundException(
          "No archived or local snapshot of partition %d precedes checkpoint position %d with an uploaded log tail through index %d, but local snapshots %s exist%s"
              .formatted(
                  partitionId,
                  eligible.checkpointPosition,
                  tail.requiredIndex,
                  localSnapshots.stream().map(PersistedSnapshot::getId).toList(),
                  uploader == null ? " and none can be uploaded" : ""));
    }
    return null;
  }

  /**
   * The snapshots of the local store, including a received bootstrap snapshot: the store reports it
   * as its latest snapshot, but not among its available snapshots.
   */
  private List<PersistedSnapshot> localSnapshots(final Set<PersistedSnapshot> available) {
    final List<PersistedSnapshot> snapshots = new ArrayList<>(available);
    snapshotStore
        .getLatestSnapshot()
        .filter(latest -> available.stream().noneMatch(s -> s.getId().equals(latest.getId())))
        .ifPresent(snapshots::add);
    return snapshots;
  }

  /**
   * Whether the snapshot precedes the checkpoint like {@link SnapshotManifest#isBefore}, matching
   * the legacy backup's strict comparison.
   */
  private static boolean isLocalSnapshotBefore(
      final PersistedSnapshot snapshot, final long checkpointPosition, final long maxIndex) {
    final var metadata = snapshot.getMetadata();
    return snapshot.getIndex() <= maxIndex
        && metadata.processedPosition() < checkpointPosition
        && metadata.lastFollowupEventPosition() < checkpointPosition
        && metadata.maxExportedPosition() < checkpointPosition;
  }

  private static ContiguityAndSegments resolveContiguityAndSegments(
      final UploadedTail tail,
      final long standaloneStartIndex,
      final long requiredIndex,
      final long previousBackupPosition,
      final boolean uploaderContiguous,
      final @Nullable ReplicatedInterval replicated) {
    if (previousBackupPosition <= 0L) {
      return standaloneOnly(tail, standaloneStartIndex);
    }

    // Same leader without a gap since the previous backup, whose checkpoint lies in the log this
    // coordinator already replicated: replicate every segment after that interval. An interval
    // not containing the previous backup, such as one recorded by an overlapping later backup,
    // proves nothing about the log in between.
    if (uploaderContiguous
        && replicated != null
        && replicated.containsCheckpoint(previousBackupPosition)) {
      final long replicationStart = Math.min(standaloneStartIndex, replicated.lastIndex() + 1L);
      if (replicationStart > requiredIndex || tail.coversFrom(replicationStart)) {
        return new ContiguityAndSegments(
            true, tail.segmentKeysCoveringFrom(replicationStart), replicationStart);
      }
      return standaloneOnly(tail, standaloneStartIndex);
    }

    // Otherwise, such as after a failover or an upload gap, walk the gap-free uploaded log back to
    // the previous checkpoint record itself: starting right after its position could still miss
    // record-less Raft entries between the two records.
    tail.extendUntilPosition(previousBackupPosition);
    final OptionalLong earliest = tail.earliestCoveredPosition();
    final boolean contiguous =
        earliest.isPresent()
            ? earliest.getAsLong() <= previousBackupPosition
            : uploaderContiguous && tail.coversFrom(1L);
    if (!contiguous) {
      return standaloneOnly(tail, standaloneStartIndex);
    }
    // the keys may start before the standalone tail; recording only the tail stays conservative
    return new ContiguityAndSegments(
        true,
        tail.segmentKeysSincePositionOrIndex(previousBackupPosition, standaloneStartIndex),
        standaloneStartIndex);
  }

  private static ContiguityAndSegments standaloneOnly(
      final UploadedTail tail, final long standaloneStartIndex) {
    return new ContiguityAndSegments(
        false, tail.segmentKeysCoveringFrom(standaloneStartIndex), standaloneStartIndex);
  }

  /**
   * Computes {@code firstLogPosition} like {@link #computeFirstLogPosition(SnapshotManifest,
   * OptionalLong)}, but never earlier than the first record the gap-free uploaded log holds: a
   * snapshot's exporter positions can point at records that were never uploaded, and claiming them
   * would let a confirmed backup range bridge a gap.
   *
   * @throws IllegalStateException if the uploaded log starts past the record right after the
   *     snapshot's minimum exported position, as a restored partition's exporters resume from that
   *     record and fail to start without it
   */
  private static long firstLogPositionCoveredByUploadedLog(
      final BackupIdentifier backupId,
      final @Nullable SnapshotManifest snapshot,
      final UploadedTail tail,
      final long standaloneStartIndex) {
    final long candidate =
        computeFirstLogPosition(snapshot, tail.earliestPositionCoveringFrom(standaloneStartIndex));
    tail.extendUntilPosition(candidate);
    final OptionalLong earliestUploaded = tail.earliestCoveredPosition();
    if (snapshot != null && !tail.coversExporters(snapshot)) {
      if (snapshot.minExportedPosition() == 0L) {
        throw new IllegalStateException(
            "Snapshot %s for backup %s requires continuous exporter coverage from index 1, but uploaded segments start at index %d (earlier log history is not backfilled once uploads exist)"
                .formatted(snapshot.snapshotId(), backupId, tail.coveredStart()));
      }
      throw new IllegalStateException(
          "Uploaded segments for backup %s start at position %s, past snapshot %s minimum exported position %d + 1; restoring this backup would fail exporter recovery (earlier log history is not backfilled once uploads exist)"
              .formatted(
                  backupId,
                  earliestUploaded.isPresent() ? earliestUploaded.getAsLong() : "<none>",
                  snapshot.snapshotId(),
                  snapshot.minExportedPosition()));
    }
    return earliestUploaded.isPresent() && earliestUploaded.getAsLong() > 0L
        ? Math.max(candidate, earliestUploaded.getAsLong())
        : candidate;
  }

  private @Nullable ReplicatedInterval replicatedIntervalFor(final UUID historyId) {
    synchronized (replicatedLock) {
      return lastReplicatedInterval != null && lastReplicatedInterval.historyId().equals(historyId)
          ? lastReplicatedInterval
          : null;
    }
  }

  private void recordReplicatedInterval(final ReplicatedInterval interval) {
    synchronized (replicatedLock) {
      lastReplicatedInterval =
          lastReplicatedInterval != null && lastReplicatedInterval.connectsTo(interval)
              ? lastReplicatedInterval.union(interval)
              : interval;
    }
  }

  /** Waits for {@code future}, rethrowing its failure; interruptible. */
  private static <T> @Nullable T await(final Future<T> future) {
    try {
      return future.get();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CancellationException("Interrupted while preparing a streaming backup");
    } catch (final ExecutionException e) {
      if (e.getCause() instanceof final RuntimeException runtime) {
        throw runtime;
      }
      throw new CompletionException(e.getCause());
    }
  }

  private static <T> @Nullable T await(final ActorFuture<T> future) {
    return await(future.toCompletableFuture());
  }

  /**
   * Whether an archived snapshot may back a backup of one history's checkpoint: it must precede the
   * checkpoint and be tagged with that history or, untagged, lie on its lineage as {@link
   * BackupLogView#snapshotsOnLineage} tells, as an untagged snapshot could otherwise hold state
   * from a branch the active history abandoned. The lineage is resolved at most once.
   */
  private final class EligibleSnapshots implements Predicate<SnapshotManifest> {

    private final LogId logId;
    private final UUID historyId;
    private final long checkpointPosition;
    private final long maxIndex;
    private @Nullable Predicate<SnapshotManifest> onLineage;

    private EligibleSnapshots(
        final LogId logId,
        final UUID historyId,
        final long checkpointPosition,
        final long maxIndex) {
      this.logId = logId;
      this.historyId = historyId;
      this.checkpointPosition = checkpointPosition;
      this.maxIndex = maxIndex;
    }

    @Override
    public boolean test(final SnapshotManifest manifest) {
      if (manifest.index() > maxIndex || !manifest.isBefore(checkpointPosition)) {
        return false;
      }
      if (manifest.historyId().isPresent()) {
        return manifest.historyId().get().equals(historyId);
      }
      @Nullable Predicate<SnapshotManifest> lineage = onLineage;
      if (lineage == null) {
        lineage = backupLogView.snapshotsOnLineage(logId, historyId);
        onLineage = lineage;
      }
      return lineage.test(manifest);
    }
  }

  /**
   * The gap-free suffix {@code [coveredStart, requiredIndex]} of one history's uploaded log that
   * {@link BackupLogView} proved so far, extended downwards only as queries need.
   *
   * <p>Coverage is monotonic: if {@code [start, requiredIndex]} is covered, so is every suffix of
   * it, and if it is not, neither is any longer range. Queries thus only prove the range between
   * the covered suffix and the highest start known not to be covered, each part at most once.
   */
  private final class UploadedTail {

    private final LogId logId;
    private final UUID historyId;
    private final long requiredIndex;
    // Canonical keys sort by ending index within this history.
    private final Map<String, UploadedSegment> segments = new TreeMap<>();
    private List<UploadedSegment> reused = List.of();
    private long coveredStart;
    private long uncoveredThrough;
    private long earliestCoveredPosition = Long.MAX_VALUE;

    private UploadedTail(final LogId logId, final UUID historyId, final long requiredIndex) {
      this.logId = logId;
      this.historyId = historyId;
      this.requiredIndex = requiredIndex;
      coveredStart = requiredIndex + 1L;
    }

    /** Whether the log tail after a snapshot at {@code snapshotIndex} is covered. */
    boolean coversTailOf(final long snapshotIndex) {
      return coversFrom(Math.max(1L, snapshotIndex + 1L));
    }

    boolean coversExporters(final SnapshotManifest snapshot) {
      final long exported = snapshot.minExportedPosition();
      if (exported == 0L) {
        // Uploads starting after a pre-record snapshot may omit only recordless Raft entries.
        return (snapshot.processedPosition() == 0L && earliestCoveredPosition == 1L)
            || coversFrom(1L);
      }
      return exported < 0L
          || exported == Long.MAX_VALUE
          || (earliestCoveredPosition != Long.MAX_VALUE
              && earliestCoveredPosition <= exported + 1L);
    }

    boolean coversFrom(final long start) {
      if (start >= coveredStart) {
        return true;
      }
      if (start <= uncoveredThrough) {
        return false;
      }
      final List<UploadedSegment> prefix =
          segments.isEmpty() ? reusablePrefix(replicatedSegments, start) : List.of();
      return extendFrom(start, prefix);
    }

    private boolean extendFrom(final long start, final List<UploadedSegment> prefix) {
      final long next = prefix.isEmpty() ? start : prefix.getLast().footer().indices().last() + 1L;
      final Optional<List<UploadedSegment>> covering =
          next >= coveredStart
              ? Optional.of(List.of())
              : backupLogView.segmentsCovering(logId, historyId, next, coveredStart - 1L);
      if (covering.isEmpty()) {
        uncoveredThrough = start;
        return false;
      }
      if (!prefix.isEmpty()) {
        reused = prefix;
        prefix.forEach(this::add);
      }
      covering.get().forEach(this::add);
      return true;
    }

    /**
     * Retain at most one page of gap-free footers per coordinator (one store and leadership term).
     * Publish only after replication succeeds. Overlapping workers can replace the page, but never
     * contribute partial proofs to one another.
     */
    private void awaitReplication(final Set<String> dependencies) {
      final var prefix = replicatedPrefix(dependencies);
      // Only segment keys are immutable; always await snapshot and history objects.
      reused.forEach(segment -> dependencies.remove(segment.key()));
      objectStore.awaitReplication(List.copyOf(dependencies));
      replicatedSegments = prefix;
    }

    private List<UploadedSegment> replicatedPrefix(final Set<String> dependencies) {
      final var prefix =
          segments.values().stream()
              .filter(segment -> dependencies.contains(segment.key()))
              .limit(MAX_CACHED_SEGMENTS)
              .toList();
      for (int i = 1; i < prefix.size(); i++) {
        if (prefix.get(i).footer().indices().first()
            != prefix.get(i - 1).footer().indices().last() + 1L) {
          return List.of();
        }
      }
      return prefix;
    }

    /**
     * One LIST checks that retention, rollup or a late writer hasn't changed the selection. On a
     * hit only the remaining tail needs probes and replication waits. On a miss the normal proof
     * runs unchanged (worst case: probe every later segment when looking for a gap).
     */
    private List<UploadedSegment> reusablePrefix(
        final List<UploadedSegment> prefix, final long start) {
      final String historyPrefix = logId.segmentsPrefix(historyId);
      if (prefix.isEmpty() || !prefix.getFirst().key().startsWith(historyPrefix)) {
        return List.of();
      }
      final long first = prefix.getFirst().footer().indices().first();
      final var lastSegment = prefix.getLast().footer().indices();
      if (start < first || start > lastSegment.last() + 1L || lastSegment.first() > requiredIndex) {
        return List.of();
      }
      // Keep in sync with SegmentListing.startAfter: skip objects ending before this index.
      final String cursor =
          first > 1
              ? new BackupSegmentKey(logId, historyId, first - 1, "ffffffffffff").key()
              : null;
      final List<StoredObject> page;
      try {
        page = objectStore.list(historyPrefix, cursor, prefix.size());
      } catch (final RuntimeException unavailable) {
        // Fall back to BackupLogView's normal retry and error handling.
        return List.of();
      }
      if (page.size() != prefix.size()) {
        return List.of();
      }
      for (int i = 0; i < page.size(); i++) {
        if (!page.get(i).key().equals(prefix.get(i).key())) {
          return List.of();
        }
      }
      return prefix;
    }

    private void add(final UploadedSegment segment) {
      if (segments.putIfAbsent(segment.key(), segment) != null) {
        return;
      }
      coveredStart = Math.min(coveredStart, segment.footer().indices().first());
      segment
          .footer()
          .positions()
          .ifPresent(p -> earliestCoveredPosition = Math.min(earliestCoveredPosition, p.first()));
    }

    long coveredStart() {
      return coveredStart;
    }

    OptionalLong earliestCoveredPosition() {
      return earliestCoveredPosition == Long.MAX_VALUE
          ? OptionalLong.empty()
          : OptionalLong.of(earliestCoveredPosition);
    }

    /**
     * Extends the covered suffix downwards until it holds {@code position}, starts at index 1, or
     * meets a gap, walking the uploaded log back with {@link BackupLogView#segmentsCoveringBackTo}.
     */
    void extendUntilPosition(final long position) {
      if (earliestCoveredPosition > position) {
        extendToCachedPage(position);
      }
      final long toIndex = coveredStart - 1L;
      if (toIndex <= uncoveredThrough || earliestCoveredPosition <= position) {
        return;
      }
      final List<UploadedSegment> extension =
          backupLogView.segmentsCoveringBackTo(logId, historyId, toIndex, position);
      extension.forEach(this::add);
      if (coveredStart > 1L && earliestCoveredPosition > position) {
        // the walk stopped at a gap right before the covered suffix
        uncoveredThrough = coveredStart - 1L;
      }
    }

    // A lagging exporter can need a whole cached page before the standalone tail.
    // Prove the intervening indices before attaching it, or walk back to the actual gap.
    private void extendToCachedPage(final long position) {
      final var page = replicatedSegments;
      if (page.isEmpty()) {
        return;
      }
      final long last = page.getLast().footer().indices().last();
      if (last >= coveredStart
          || last <= uncoveredThrough
          || page.stream()
              .flatMap(s -> s.footer().positions().stream())
              .noneMatch(p -> p.last() >= position)) {
        return;
      }
      final var prefix = reusablePrefix(page, last);
      if (!prefix.isEmpty()) {
        extendFrom(last, prefix);
      }
    }

    /** Earliest record position in the covered segments retained from {@code startIndex}. */
    OptionalLong earliestPositionCoveringFrom(final long startIndex) {
      coversFrom(startIndex);
      return segments.values().stream()
          .filter(segment -> segment.footer().indices().last() >= startIndex)
          .flatMap(segment -> segment.footer().positions().stream())
          .mapToLong(PositionRange::first)
          .min();
    }

    List<String> segmentKeysCoveringFrom(final long startIndex) {
      coversFrom(startIndex);
      return segmentKeys(segment -> segment.footer().indices().last() >= startIndex);
    }

    /**
     * Keys of the covered segments holding a record at or after {@code position}, or entries from
     * {@code standaloneStartIndex} on. A segment whose last record is at {@code position} is kept,
     * as it may also hold later record-less entries.
     */
    List<String> segmentKeysSincePositionOrIndex(
        final long position, final long standaloneStartIndex) {
      // the latest segment whose records all precede position, and every one ending before it,
      // only hold entries preceding the record at position
      final long precedingUpToIndex =
          segments.values().stream()
              .filter(s -> s.footer().positions().filter(p -> p.last() < position).isPresent())
              .mapToLong(s -> s.footer().indices().last())
              .max()
              .orElse(Long.MIN_VALUE);
      return segmentKeys(
          segment ->
              segment.footer().indices().last() >= standaloneStartIndex
                  || segment.footer().indices().last() > precedingUpToIndex);
    }

    private List<String> segmentKeys(final Predicate<UploadedSegment> needed) {
      return segments.values().stream().filter(needed).map(UploadedSegment::key).toList();
    }
  }

  /**
   * One preparation, used once. Its phases each own what {@link #cancel()} must stop and when
   * {@link #workerExited()} settles:
   *
   * <pre>
   * AWAITING_COMMIT ──committed──► FLUSHING ──flushed──► WORKING
   *   cancel: stop waiting,         cancel: exit once     cancel: drop the queued task, or
   *   exit right away               the flush settled     interrupt the worker and exit with it
   * </pre>
   *
   * Any failure before the worker runs fails the preparation and exits right away.
   */
  private final class Preparation implements PrepareHandle {

    private final BackupIdentifier backupId;
    private final BackupDescriptor descriptor;
    private final CompletableFuture<Void> checkpointCommitted = new CompletableFuture<>();
    private final CompletableFuture<PreparedBackup> result = new CompletableFuture<>();
    private final CompletableFuture<Void> workerExited = new CompletableFuture<>();
    private final Object lock = new Object();

    // guarded by lock
    private Phase phase = Phase.AWAITING_COMMIT;
    private boolean cancelled;
    private @Nullable CompletableFuture<Long> commitFuture;
    private @Nullable PersistedSnapshot reservedSnapshot;
    private @Nullable WorkerTask workerTask;
    private boolean workerStarted;
    private @Nullable Thread workerThread;

    private Preparation(final BackupIdentifier backupId, final BackupDescriptor descriptor) {
      this.backupId = backupId;
      this.descriptor = descriptor;
    }

    void start() {
      final CompletableFuture<Long> committing;
      try {
        committing =
            Objects.requireNonNull(
                commitAwaiter.awaitCommitIndexForPosition(descriptor.checkpointPosition()),
                "commitAwaiter returned null future");
      } catch (final RuntimeException e) {
        fail(e);
        return;
      }
      synchronized (lock) {
        commitFuture = committing;
      }
      committing.whenComplete(this::onCommitted);
    }

    private void onCommitted(final @Nullable Long committedIndex, final @Nullable Throwable error) {
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        commitFuture = null;
        if (error == null) {
          phase = Phase.FLUSHING;
        }
      }
      if (error != null) {
        fail(unwrap(error));
        return;
      }
      checkpointCommitted.complete(null);
      // a checkpointCommitted listener may have cancelled; no flush serves this preparation yet
      synchronized (lock) {
        if (cancelled) {
          workerExited.complete(null);
          return;
        }
      }
      final long targetIndex = Math.max(0L, Objects.requireNonNull(committedIndex));
      final ActorFuture<UploadResult> flush;
      try {
        flush =
            descriptor.snapshotId().isPresent()
                ? flushCheckpoint(targetIndex, descriptor.snapshotId().orElseThrow())
                : logFlusher.uploadUpTo(targetIndex, 0L);
      } catch (final RuntimeException e) {
        fail(e);
        return;
      }
      // not the calling actor: an actor-bound callback would be discarded if it closes first
      flush.onComplete(
          (uploadResult, flushError) -> onFlushed(targetIndex, uploadResult, flushError),
          Runnable::run);
    }

    private ActorFuture<UploadResult> flushCheckpoint(
        final long targetIndex, final String snapshotId) {
      // Submit both reads before either callback: the snapshot-store actor cannot call itself.
      final var reserved = snapshotStore.getReservedSnapshot(backupId.checkpointId(), snapshotId);
      final var available = snapshotStore.getAvailableSnapshots();
      return reserved.andThen(
          snapshot ->
              available.andThen(
                  snapshots ->
                      snapshot.isPresent()
                          ? flushFromSnapshot(targetIndex, snapshot.get(), snapshots)
                          : flushWithReplacement(targetIndex, snapshots),
                  Runnable::run),
          Runnable::run);
    }

    // The command can outlive its leader's reservation. Pin a local replacement before flushing;
    // unlike the original checkpoint reservation, this one belongs to the preparation.
    private ActorFuture<UploadResult> flushWithReplacement(
        final long targetIndex, final Set<PersistedSnapshot> available) {
      final var replacement =
          localSnapshots(available).stream()
              .filter(
                  snapshot ->
                      isLocalSnapshotBefore(snapshot, descriptor.checkpointPosition(), targetIndex))
              .min(NEWEST_LOCAL_FIRST)
              .orElseThrow(
                  () ->
                      new SnapshotNotFoundException(
                          "No eligible local snapshot for checkpoint " + backupId.checkpointId()));
      return replacement
          .reserve()
          .andThen(
              pin -> {
                workerExited.whenComplete((ignored, error) -> pin.release());
                return flushFromSnapshot(targetIndex, replacement, available);
              },
              Runnable::run);
    }

    private ActorFuture<UploadResult> flushFromSnapshot(
        final long targetIndex,
        final PersistedSnapshot snapshot,
        final Set<PersistedSnapshot> available) {
      if (!isLocalSnapshotBefore(snapshot, descriptor.checkpointPosition(), targetIndex)) {
        throw new SnapshotNotFoundException("Ineligible checkpoint snapshot " + snapshot.getId());
      }
      // An older reservation can still be waiting on its store lookup. Account for its exporter
      // requirements as well as its replay index before skipping any retained entries.
      final long from =
          available.stream()
              .mapToLong(StreamingBackupCoordinator::replayStart)
              .reduce(replayStart(snapshot), Math::min);
      synchronized (lock) {
        if (cancelled) {
          throw new CancellationException("Streaming backup cancelled");
        }
        reservedSnapshot = snapshot;
      }
      return logFlusher.uploadUpTo(targetIndex, from);
    }

    private void onFlushed(
        final long targetIndex,
        final @Nullable UploadResult uploadResult,
        final @Nullable Throwable error) {
      final var task =
          new WorkerTask(() -> runWorker(targetIndex, Objects.requireNonNull(uploadResult)));
      synchronized (lock) {
        if (cancelled) {
          workerExited.complete(null);
          return;
        }
        if (error == null) {
          phase = Phase.WORKING;
          workerTask = task;
        }
      }
      if (error != null) {
        fail(unwrap(error));
        return;
      }
      try {
        workerExecutor.execute(task);
      } catch (final RuntimeException e) {
        fail(e);
        return;
      }
      // cancel() may have run before the task was queued, when removing it was still a no-op
      final boolean cancelledBeforeQueued;
      synchronized (lock) {
        cancelledBeforeQueued = cancelled;
      }
      if (cancelledBeforeQueued) {
        removeQueued(task);
      }
    }

    private void runWorker(final long targetIndex, final UploadResult uploadResult) {
      final @Nullable PersistedSnapshot snapshot;
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        snapshot = reservedSnapshot;
        workerStarted = true;
        workerThread = Thread.currentThread();
      }
      try {
        result.complete(prepareOnWorker(backupId, descriptor, targetIndex, uploadResult, snapshot));
      } catch (final RuntimeException e) {
        result.completeExceptionally(e);
      } finally {
        synchronized (lock) {
          workerThread = null;
        }
        // never carry this preparation's interrupt into the executor's next task
        Thread.interrupted();
        workerExited.complete(null);
      }
    }

    private void fail(final Throwable error) {
      checkpointCommitted.completeExceptionally(error);
      result.completeExceptionally(error);
      workerExited.complete(null);
    }

    private void removeQueued(final WorkerTask task) {
      if (workerExecutor instanceof final BoundedVirtualThreadExecutor bounded) {
        // a cancelled task never runs; queued behind blocked workers it would only pile up
        bounded.remove(task);
      }
    }

    @Override
    public CompletableFuture<Void> checkpointCommitted() {
      return checkpointCommitted;
    }

    @Override
    public CompletableFuture<PreparedBackup> result() {
      return result;
    }

    @Override
    public CompletableFuture<Void> workerExited() {
      return workerExited;
    }

    @Override
    public void cancel() {
      final @Nullable CompletableFuture<Long> commit;
      final @Nullable WorkerTask task;
      final boolean exitNow;
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        cancelled = true;
        commit = commitFuture;
        task = workerTask;
        exitNow = phase == Phase.AWAITING_COMMIT;
        if (workerThread != null) {
          // under lock, so a thread the executor reused after the worker finished is never hit
          workerThread.interrupt();
        }
      }
      final var cancellation = new CancellationException("Streaming backup cancelled");
      checkpointCommitted.completeExceptionally(cancellation);
      result.completeExceptionally(cancellation);
      if (commit != null) {
        commit.cancel(true);
      }
      if (task != null) {
        task.cancel(false);
        removeQueued(task);
      }
      if (exitNow) {
        workerExited.complete(null);
      }
    }

    private static Throwable unwrap(final Throwable error) {
      return error instanceof CompletionException && error.getCause() != null
          ? error.getCause()
          : error;
    }

    /** Completes {@link #workerExited} itself if it ends without running the worker. */
    private final class WorkerTask extends FutureTask<Void> {

      private WorkerTask(final Runnable worker) {
        super(worker, null);
      }

      @Override
      protected void done() {
        final boolean started;
        synchronized (lock) {
          started = workerStarted;
        }
        if (!started) {
          result.completeExceptionally(new CancellationException("Streaming backup cancelled"));
          workerExited.complete(null);
        }
      }
    }
  }

  private enum Phase {
    AWAITING_COMMIT,
    FLUSHING,
    WORKING
  }

  /**
   * Segments a backup replicates and the first log index they are known to cover from.
   *
   * @param replicatedFromIndex lower bound of the gap-free log, up to the required index, that the
   *     segment keys cover
   */
  private record ContiguityAndSegments(
      boolean contiguous, List<String> segmentKeys, long replicatedFromIndex) {}

  /**
   * Gap-free log index range {@code [firstIndex, lastIndex]} of one history whose segments this
   * coordinator awaited replication for, together with the checkpoint positions of the backups that
   * replicated it. Every checkpoint position between the first and last one lies within the range,
   * because positions grow with log indices.
   */
  private record ReplicatedInterval(
      UUID historyId,
      long firstIndex,
      long lastIndex,
      long firstCheckpointPosition,
      long lastCheckpointPosition) {

    boolean containsCheckpoint(final long checkpointPosition) {
      return firstCheckpointPosition <= checkpointPosition
          && checkpointPosition <= lastCheckpointPosition;
    }

    /** Whether {@code other} overlaps or directly follows or precedes this range. */
    boolean connectsTo(final ReplicatedInterval other) {
      return historyId.equals(other.historyId())
          && other.firstIndex() <= lastIndex + 1L
          && firstIndex <= other.lastIndex() + 1L;
    }

    ReplicatedInterval union(final ReplicatedInterval other) {
      return new ReplicatedInterval(
          historyId,
          Math.min(firstIndex, other.firstIndex()),
          Math.max(lastIndex, other.lastIndex()),
          Math.min(firstCheckpointPosition, other.firstCheckpointPosition()),
          Math.max(lastCheckpointPosition, other.lastCheckpointPosition()));
    }
  }

  /**
   * Waits until Raft commits at least {@code checkpointPosition} and returns a committed Raft log
   * index covering {@code checkpointPosition}.
   */
  @FunctionalInterface
  public interface CommitAwaiter {
    CompletableFuture<Long> awaitCommitIndexForPosition(long checkpointPosition);
  }

  /**
   * Flushes through {@code targetIndex}, coalescing concurrent requests from the earliest {@code
   * replayStart} (inclusive, or zero for the normal periodic start).
   */
  @FunctionalInterface
  public interface LogFlusher {
    ActorFuture<UploadResult> uploadUpTo(long targetIndex, long replayStart);
  }

  /**
   * One-shot handle for an in-flight streaming backup preparation, separating cancellation and
   * worker-exit draining from the logical preparation result.
   */
  public interface PrepareHandle {
    /**
     * Completes once Raft committed the checkpoint position, before the log flush starts; fails if
     * preparation fails or is cancelled first.
     */
    CompletableFuture<Void> checkpointCommitted();

    CompletableFuture<PreparedBackup> result();

    /** Completes once the preparation's log flush and worker have exited, even if cancelled. */
    CompletableFuture<Void> workerExited();

    void cancel();
  }

  /**
   * Prepared lightweight manifest-only backup and its confirmation metadata.
   *
   * @param contiguousWithBackupPosition checkpoint position of the previous backup the uploaded log
   *     was verified to continue without a gap, or {@link CheckpointRecord#NOT_CONTIGUOUS}, so that
   *     confirming the backup starts a new backup range even if {@code firstLogPosition} directly
   *     follows the previous backup's checkpoint position
   */
  public record PreparedBackup(
      Backup backup, long firstLogPosition, long contiguousWithBackupPosition) {
    public PreparedBackup {
      Objects.requireNonNull(backup, "backup");
    }

    public boolean contiguous() {
      return contiguousWithBackupPosition > 0L;
    }
  }
}
