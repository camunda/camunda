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
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotArchive.ArchivedSnapshot;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Prepares lightweight manifest-only streaming backups without forcing a local RocksDB snapshot or
 * copying segment/snapshot files under {@code contents/}.
 *
 * <p>For each backup, {@link #startPrepare(BackupIdentifier, BackupDescriptor)}:
 *
 * <ol>
 *   <li>Waits until Raft commits the checkpoint position itself before capturing the flush target
 *       index.
 *   <li>Flushes the continuous log uploader through that committed index.
 *   <li>Validates merged segment-footer intervals in {@link ObjectStore} and selects the newest
 *       complete snapshot preceding {@code checkpointPosition} whose log tail {@code
 *       [snapshot.index() + 1, targetIndex]} is provably gap-free (falling back to reserving and
 *       uploading a qualifying local snapshot, coalesced with {@link SnapshotUploader} via {@link
 *       SnapshotArchive}).
 *   <li>Determines contiguity relative to the previous confirmed backup from the proven gap-free
 *       segment suffix, collects all dependency keys (including intervening segments since the
 *       previous replicated checkpoint), and awaits {@link
 *       ObjectStore#awaitReplication(java.util.Collection)}.
 *   <li>Assembles a lightweight {@link Backup} with empty {@code snapshot} and {@code segments}
 *       file sets, carrying {@code historyId}, {@code clusterId}, {@code tenantId}, {@code
 *       snapshotId}, and {@code firstLogPosition} on its {@link BackupDescriptor}.
 * </ol>
 */
public final class StreamingBackupCoordinator {

  private static final Logger LOG = LoggerFactory.getLogger(StreamingBackupCoordinator.class);
  private static final int LIST_PAGE_SIZE = 1_000;

  private static final Comparator<PersistedSnapshot> NEWEST_LOCAL_FIRST =
      Comparator.comparingLong(PersistedSnapshot::getIndex)
          .reversed()
          .thenComparing(Comparator.comparingLong(PersistedSnapshot::getTerm).reversed())
          .thenComparing(Comparator.comparing(PersistedSnapshot::getId).reversed());

  private final int partitionId;
  private final ObjectStore objectStore;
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
            CompletableFuture.completedFuture(
                Math.max(
                    0L,
                    Objects.requireNonNull(commitIndexSupplier, "commitIndexSupplier")
                        .getAsLong())),
        logFlusher,
        snapshotUploader,
        workerExecutor);
  }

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
  }

  /**
   * Asynchronously prepares a lightweight manifest-only backup for {@code backupId}. Convenience
   * wrapper over {@link #startPrepare(BackupIdentifier, BackupDescriptor)}.
   */
  public CompletableFuture<PreparedBackup> prepare(
      final BackupIdentifier backupId, final BackupDescriptor descriptor) {
    return startPrepare(backupId, descriptor).result();
  }

  /**
   * Starts a one-shot asynchronous preparation for {@code backupId}, returning a {@link
   * PrepareHandle} whose {@link PrepareHandle#cancel()} interrupts any active worker under lock and
   * whose {@link PrepareHandle#workerExited()} settles only once all worker I/O and snapshot
   * reservations have exited.
   */
  public PrepareHandle startPrepare(
      final BackupIdentifier backupId, final BackupDescriptor descriptor) {
    Objects.requireNonNull(backupId, "backupId");
    Objects.requireNonNull(descriptor, "descriptor");

    final var preparation = new Preparation(backupId, descriptor);
    preparation.start();
    return preparation;
  }

  /**
   * Computes a streaming backup's standalone {@code firstLogPosition}: the earliest position
   * covered by its selected snapshot (and retained {@code .seg} tail), or {@code 1} if no snapshot
   * was selected or the snapshot has index {@code 0} (retaining the log from index {@code 1}).
   */
  public static long computeFirstLogPosition(final @Nullable SnapshotManifest snapshot) {
    if (snapshot == null || snapshot.index() <= 0L) {
      return 1L;
    }
    final long processed = snapshot.processedPosition();
    final long minExported = snapshot.minExportedPosition();
    if (minExported > 0L && processed > 0L) {
      return Math.min(processed, minExported);
    }
    if (processed > 0L) {
      return processed;
    }
    return 1L;
  }

  /**
   * Computes {@code firstLogPosition} from the selected snapshot and the first record position of
   * the retained {@code .seg} tail that starts after it. Upload progress can cap a snapshot's index
   * below its processed and exported positions, so the retained tail may start well before the
   * metadata positions; the earlier of both is the earliest position the backup actually covers.
   */
  static long computeFirstLogPosition(
      final @Nullable SnapshotManifest snapshot, final OptionalLong retainedTailFirstPosition) {
    final long fromSnapshot = computeFirstLogPosition(snapshot);
    if (retainedTailFirstPosition.isEmpty() || retainedTailFirstPosition.getAsLong() <= 0L) {
      return fromSnapshot;
    }
    return Math.min(fromSnapshot, retainedTailFirstPosition.getAsLong());
  }

  /**
   * Computes {@code firstLogPosition} like {@link #computeFirstLogPosition(SnapshotManifest,
   * OptionalLong)}, but never earlier than the first record the gap-free uploaded log actually
   * contains. A snapshot's exporter positions can point at records that were never uploaded (for
   * example when log uploads started after the snapshot's exporters had last exported); claiming
   * them would let a confirmed backup range bridge a gap in the uploaded log.
   */
  private static long firstLogPositionCoveredByUploadedLog(
      final @Nullable SnapshotManifest snapshot,
      final SegmentTailAnalyzer segmentTail,
      final long standaloneStartIndex) {
    final long candidate =
        computeFirstLogPosition(
            snapshot, segmentTail.earliestPositionCoveringFrom(standaloneStartIndex));
    segmentTail.extendUntilPositionOrBeginning(standaloneStartIndex, candidate);
    final OptionalLong earliestUploaded = segmentTail.earliestCoveredPosition();
    if (earliestUploaded.isEmpty() || earliestUploaded.getAsLong() <= 0L) {
      return candidate;
    }
    return Math.max(candidate, earliestUploaded.getAsLong());
  }

  private PreparedBackup finalizeOnWorker(
      final BackupIdentifier backupId,
      final BackupDescriptor descriptor,
      final long targetIndex,
      final LogUploader.UploadResult uploadResult,
      final ReleaseTracker releases) {
    if (uploadResult instanceof LogUploader.UploadResult.Deferred) {
      throw new IllegalStateException(
          "Cannot take streaming backup %s: cluster identity is not yet available"
              .formatted(backupId));
    }

    final HistoryInfo history =
        historySupplier
            .current()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Cannot take streaming backup %s: cluster identity is not yet available"
                            .formatted(backupId)));
    final UploadedPosition uploaded =
        uploadProgress
            .current()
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

    final LogId logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
    final long requiredIndex = Math.max(1L, targetIndex);
    final long previousBackupPosition = descriptor.firstLogPosition().orElse(-1L);
    final @Nullable ReplicatedInterval replicated = replicatedIntervalFor(history.historyId());
    final Optional<SnapshotManifest> cachedSnapshot =
        cachedEligibleSnapshot(history.historyId(), checkpointPosition);
    final var archivedSnapshots = new ArchivedSnapshots(logId);

    final var segmentTail =
        SegmentTailAnalyzer.open(
            objectStore,
            logId,
            history.historyId(),
            requiredIndex,
            listingStartIndex(
                cachedSnapshot,
                replicated,
                () ->
                    newestEligibleArchivedIndex(
                        archivedSnapshots.get(), history.historyId(), checkpointPosition),
                requiredIndex));
    final @Nullable SnapshotManifest selectedSnapshot =
        selectOrUploadSnapshot(
            logId,
            history,
            checkpointPosition,
            requiredIndex,
            segmentTail,
            cachedSnapshot,
            archivedSnapshots,
            releases);

    final long standaloneStartIndex =
        selectedSnapshot != null ? Math.max(1L, selectedSnapshot.index() + 1L) : 1L;
    if (standaloneStartIndex <= requiredIndex && !segmentTail.coversFrom(standaloneStartIndex)) {
      if (selectedSnapshot == null) {
        throw new SnapshotNotFoundException(
            "No archived or local snapshot precedes checkpoint position %d and uploaded segments only cover continuously from index %d through %d"
                .formatted(checkpointPosition, segmentTail.coveredStart(), requiredIndex));
      }
      throw new IllegalStateException(
          "Uploaded segments do not continuously cover required tail [%d, %d] after snapshot %s"
              .formatted(standaloneStartIndex, requiredIndex, selectedSnapshot.snapshotId()));
    }

    final ContiguityAndSegments resolved =
        resolveContiguityAndSegments(
            segmentTail,
            standaloneStartIndex,
            requiredIndex,
            previousBackupPosition,
            uploaded.contiguous(),
            replicated);
    final long firstLogPosition =
        firstLogPositionCoveredByUploadedLog(selectedSnapshot, segmentTail, standaloneStartIndex);

    final var dependencyKeys = new LinkedHashSet<String>();
    dependencyKeys.add(logId.historyManifestKey(history.historyId()));
    if (selectedSnapshot != null) {
      dependencyKeys.addAll(SnapshotArchive.objectKeys(logId, selectedSnapshot));
    }
    dependencyKeys.addAll(resolved.segmentKeys());
    if (segmentTail.earliestCoveredPosition().isPresent()) {
      // A lagging exporter can make the backup cover records before the standalone tail; those
      // segments must be replicated as well before the manifest confirms them.
      dependencyKeys.addAll(
          segmentTail.segmentKeysSincePositionOrIndex(firstLogPosition - 1L, standaloneStartIndex));
    }

    objectStore.awaitReplication(List.copyOf(dependencyKeys));
    recordReplicatedInterval(
        new ReplicatedInterval(
            history.historyId(),
            resolved.replicatedFromIndex(),
            requiredIndex,
            checkpointPosition,
            checkpointPosition));

    final BackupDescriptorImpl lightweightDescriptor =
        new BackupDescriptorImpl(
            selectedSnapshot != null
                ? Optional.of(selectedSnapshot.snapshotId())
                : Optional.empty(),
            OptionalLong.of(firstLogPosition),
            checkpointPosition,
            descriptor.numberOfPartitions(),
            VersionUtil.getVersion(),
            descriptor.checkpointTimestamp(),
            descriptor.checkpointType(),
            Optional.of(history.historyId()),
            Optional.of(history.clusterId()),
            Optional.of(history.tenantId()));

    final Backup backup =
        new BackupImpl(
            backupId,
            lightweightDescriptor,
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));
    return new PreparedBackup(
        backup, firstLogPosition, resolved.contiguous() ? previousBackupPosition : -1L);
  }

  private Optional<SnapshotManifest> cachedEligibleSnapshot(
      final UUID historyId, final long checkpointPosition) {
    if (snapshotUploader == null) {
      return Optional.empty();
    }
    return snapshotUploader
        .latestUploaded()
        .filter(manifest -> isEligibleManifest(manifest, historyId, checkpointPosition));
  }

  /**
   * Lowest segment index the backup is expected to need: the tail after the snapshot the background
   * uploader already archived, or the segments after the last replicated backup of this leader.
   * Without either hint, for example right after a failover, the tail after the newest archived
   * snapshot the backup can use bounds it instead, and only without any listing starts at the
   * beginning of the history.
   */
  private static long listingStartIndex(
      final Optional<SnapshotManifest> cachedSnapshot,
      final @Nullable ReplicatedInterval replicated,
      final Supplier<OptionalLong> newestEligibleArchivedIndex,
      final long requiredIndex) {
    long start = Long.MAX_VALUE;
    if (cachedSnapshot.isPresent()) {
      start = Math.min(start, cachedSnapshot.get().index() + 1L);
    }
    if (replicated != null) {
      start = Math.min(start, replicated.lastIndex() + 1L);
    }
    if (start == Long.MAX_VALUE) {
      final OptionalLong archivedIndex = newestEligibleArchivedIndex.get();
      if (archivedIndex.isEmpty()) {
        return 1L;
      }
      start = archivedIndex.getAsLong() + 1L;
    }
    return Math.max(1L, Math.min(start, requiredIndex));
  }

  private static OptionalLong newestEligibleArchivedIndex(
      final List<ArchivedSnapshot> archived, final UUID historyId, final long checkpointPosition) {
    return archived.stream()
        .map(ArchivedSnapshot::manifest)
        .filter(manifest -> isEligibleManifest(manifest, historyId, checkpointPosition))
        .mapToLong(SnapshotManifest::index)
        .findFirst();
  }

  private @Nullable SnapshotManifest selectOrUploadSnapshot(
      final LogId logId,
      final HistoryInfo history,
      final long checkpointPosition,
      final long requiredIndex,
      final SegmentTailAnalyzer segmentTail,
      final Optional<SnapshotManifest> cachedSnapshot,
      final ArchivedSnapshots archivedSnapshots,
      final ReleaseTracker releases) {
    final UUID historyId = history.historyId();

    // Fast path: background SnapshotUploader already archived a qualifying snapshot with a complete
    // uploaded log tail.
    if (cachedSnapshot.isPresent()
        && snapshotCoversTail(cachedSnapshot.get().index(), requiredIndex, segmentTail)
        && snapshotArchive.getManifest(logId, cachedSnapshot.get().snapshotId()).isPresent()) {
      return cachedSnapshot.get();
    }

    // Archive scan: reuse the newest complete archived snapshot preceding checkpointPosition whose
    // log tail is completely covered by uploaded segments.
    for (final ArchivedSnapshot candidate : archivedSnapshots.get()) {
      final SnapshotManifest manifest = candidate.manifest();
      if (isEligibleManifest(manifest, historyId, checkpointPosition)
          && snapshotCoversTail(manifest.index(), requiredIndex, segmentTail)) {
        return manifest;
      }
    }

    // Without a qualifying archived snapshot, a log uploaded continuously from index 1 is a
    // complete
    // restore source on its own, so no local snapshot needs to be uploaded.
    if (segmentTail.coversFrom(1L)) {
      LOG.debug(
          "No archived snapshot precedes checkpoint position {} on partition {}; uploaded log covers [1, {}]",
          checkpointPosition,
          partitionId,
          requiredIndex);
      return null;
    }

    // Fallback: check local PersistedSnapshotStore and upload the newest qualifying snapshot whose
    // tail is covered. Concurrent uploads of the same snapshot coalesce inside SnapshotArchive.
    final Set<PersistedSnapshot> localSnapshots =
        awaitActorFuture(snapshotStore.getAvailableSnapshots());
    final List<PersistedSnapshot> qualifyingLocals =
        localSnapshots.stream()
            .filter(snapshot -> isLocalSnapshotBefore(snapshot, checkpointPosition))
            .filter(snapshot -> snapshotCoversTail(snapshot.getIndex(), requiredIndex, segmentTail))
            .sorted(NEWEST_LOCAL_FIRST)
            .toList();
    for (final PersistedSnapshot localSnapshot : qualifyingLocals) {
      final @Nullable SnapshotReservation reservation = reserve(localSnapshot, releases);
      if (reservation == null) {
        continue;
      }
      try {
        final long startNanos = System.nanoTime();
        final SnapshotArchive.UploadResult uploadResult =
            snapshotArchive.uploadIfAbsent(logId, localSnapshot, Optional.of(historyId));
        final Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
        final SnapshotManifest manifest = uploadResult.manifest();
        // An archived manifest for the same snapshot ID that already existed is returned as is,
        // even if it was written for another history.
        if (!isEligibleManifest(manifest, historyId, checkpointPosition)
            || !snapshotCoversTail(manifest.index(), requiredIndex, segmentTail)) {
          LOG.warn(
              "Archived manifest of local snapshot {} on partition {} has history {} or a log tail that is not covered; trying next candidate",
              localSnapshot.getId(),
              partitionId,
              manifest.historyId());
          continue;
        }
        if (snapshotUploader != null) {
          snapshotUploader.recordUploadedExternally(uploadResult, elapsed);
        }
        LOG.debug(
            "Uploaded local snapshot {} on demand for partition {} backup",
            localSnapshot.getId(),
            partitionId);
        return manifest;
      } finally {
        releases.track(release(localSnapshot, reservation));
      }
    }

    return null;
  }

  /**
   * Reserves {@code snapshot}, returning {@code null} if it was purged first. If waiting for the
   * reservation fails (for example because cancellation interrupted this worker), a reservation the
   * snapshot store grants afterwards is released and tracked, so it cannot pin the snapshot.
   */
  private @Nullable SnapshotReservation reserve(
      final PersistedSnapshot snapshot, final ReleaseTracker releases) {
    final ActorFuture<SnapshotReservation> reserving = snapshot.reserve();
    try {
      return awaitActorFuture(reserving);
    } catch (final SnapshotNotFoundException e) {
      LOG.debug(
          "Local snapshot {} was purged before reservation on partition {}; trying next candidate",
          snapshot.getId(),
          partitionId,
          e);
      return null;
    } catch (final RuntimeException e) {
      releases.track(releaseWhenGranted(snapshot, reserving));
      throw e;
    }
  }

  private static CompletableFuture<Void> releaseWhenGranted(
      final PersistedSnapshot snapshot, final ActorFuture<SnapshotReservation> reserving) {
    final var released = new CompletableFuture<Void>();
    reserving.onComplete(
        (reservation, error) -> {
          if (error != null || reservation == null) {
            released.complete(null);
          } else {
            release(snapshot, reservation)
                .whenComplete((ignored, ignoredError) -> released.complete(null));
          }
        },
        Runnable::run);
    return released;
  }

  private static CompletableFuture<Void> release(
      final PersistedSnapshot snapshot, final SnapshotReservation reservation) {
    final var released = new CompletableFuture<Void>();
    final ActorFuture<Void> releasing;
    try {
      releasing = reservation.release();
    } catch (final RuntimeException e) {
      LOG.debug("Failed to release fallback snapshot reservation for {}", snapshot.getId(), e);
      released.complete(null);
      return released;
    }
    if (releasing == null) {
      released.complete(null);
      return released;
    }
    releasing.onComplete(
        (ignored, error) -> {
          if (error != null) {
            LOG.debug(
                "Failed to release fallback snapshot reservation for {}", snapshot.getId(), error);
          }
          released.complete(null);
        },
        Runnable::run);
    return released;
  }

  private static boolean snapshotCoversTail(
      final long snapshotIndex, final long requiredIndex, final SegmentTailAnalyzer segmentTail) {
    final long tailStart = Math.max(1L, snapshotIndex + 1L);
    return tailStart > requiredIndex || segmentTail.coversFrom(tailStart);
  }

  private static ContiguityAndSegments resolveContiguityAndSegments(
      final SegmentTailAnalyzer segmentTail,
      final long standaloneStartIndex,
      final long requiredIndex,
      final long previousBackupPosition,
      final boolean uploaderContiguous,
      final @Nullable ReplicatedInterval replicated) {
    if (previousBackupPosition <= 0L) {
      return standaloneOnly(segmentTail, standaloneStartIndex);
    }

    // Same-leader fast path when no prior gap occurred and the previous backup's checkpoint lies in
    // the log this leader already replicated: verify and replicate every segment after that
    // replicated interval as well as the standalone snapshot tail. A replicated interval that does
    // not contain the previous backup (for example one recorded by an overlapping backup that
    // started before it was confirmed) proves nothing about the log in between.
    if (uploaderContiguous
        && replicated != null
        && replicated.containsCheckpoint(previousBackupPosition)) {
      final long replicationStart = Math.min(standaloneStartIndex, replicated.lastIndex() + 1L);
      if (replicationStart > requiredIndex || segmentTail.coversFrom(replicationStart)) {
        return new ContiguityAndSegments(
            true, segmentTail.segmentKeysCoveringFrom(replicationStart), replicationStart);
      }
      return standaloneOnly(segmentTail, standaloneStartIndex);
    }

    // First backup on this leader (e.g. after failover) or after an earlier log-upload gap:
    // inspect the proven gap-free suffix ending at requiredIndex back to the previous checkpoint
    // record so both contiguity (even after a prior gap was already isolated by an earlier backup)
    // and intervening replication dependencies are determined from object-store ground truth. The
    // suffix must contain that record itself: a suffix starting right at the next record position
    // could still miss non-application Raft entries written between the two records.
    segmentTail.extendUntilPositionOrBeginning(standaloneStartIndex, previousBackupPosition);

    final OptionalLong earliestCoveredPos = segmentTail.earliestCoveredPosition();
    final boolean contiguous;
    if (earliestCoveredPos.isPresent()) {
      contiguous = earliestCoveredPos.getAsLong() <= previousBackupPosition;
    } else {
      // Only non-application entries exist in the segment chain (no record positions in footers).
      contiguous = uploaderContiguous && segmentTail.coversFrom(1L);
    }

    if (!contiguous) {
      return standaloneOnly(segmentTail, standaloneStartIndex);
    }

    final List<String> keys =
        segmentTail.segmentKeysSincePositionOrIndex(previousBackupPosition, standaloneStartIndex);
    // The keys may start before the standalone tail; recording only the tail stays conservative.
    return new ContiguityAndSegments(true, keys, standaloneStartIndex);
  }

  private static ContiguityAndSegments standaloneOnly(
      final SegmentTailAnalyzer segmentTail, final long standaloneStartIndex) {
    return new ContiguityAndSegments(
        false, segmentTail.segmentKeysCoveringFrom(standaloneStartIndex), standaloneStartIndex);
  }

  private @Nullable ReplicatedInterval replicatedIntervalFor(final UUID historyId) {
    synchronized (replicatedLock) {
      if (lastReplicatedInterval != null && lastReplicatedInterval.historyId().equals(historyId)) {
        return lastReplicatedInterval;
      }
      return null;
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

  private static boolean isEligibleManifest(
      final SnapshotManifest manifest, final UUID historyId, final long checkpointPosition) {
    return manifest.isBefore(checkpointPosition)
        && (manifest.historyId().isEmpty() || manifest.historyId().get().equals(historyId));
  }

  private static boolean isLocalSnapshotBefore(
      final PersistedSnapshot snapshot, final long checkpointPosition) {
    final var metadata = snapshot.getMetadata();
    return metadata.processedPosition() < checkpointPosition
        && metadata.lastFollowupEventPosition() < checkpointPosition
        && metadata.maxExportedPosition() < checkpointPosition;
  }

  private static <T> T awaitActorFuture(final ActorFuture<T> future) {
    try {
      return future.toCompletableFuture().get();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new UncheckedIOException(
          new InterruptedIOException("Interrupted waiting for snapshot"));
    } catch (final ExecutionException e) {
      final Throwable cause = e.getCause();
      if (cause instanceof final RuntimeException runtime) {
        throw runtime;
      }
      if (cause instanceof final IOException io) {
        throw new UncheckedIOException(io);
      }
      throw new CompletionException(cause);
    }
  }

  private static Throwable unwrapCompletionException(final Throwable error) {
    if (error instanceof final CompletionException ce && ce.getCause() != null) {
      return ce.getCause();
    }
    return error;
  }

  /**
   * Proves which index suffix {@code [coveredStart, requiredIndex]} the uploaded {@code .seg}
   * objects of one history cover without a gap, reading footers lazily as queries need lower
   * coverage.
   *
   * <p>Coverage starts at a segment containing {@code requiredIndex} and extends downwards through
   * segments ending at or right below the lowest covered index. When no lower segment connects,
   * segments ending after {@code requiredIndex} are tried as well, since one that ends later can
   * still start lower, for example a rollup of the segments around it. Segments whose footer cannot
   * be read or does not match its key are skipped, so they only break coverage if no valid
   * alternative covers their range.
   *
   * <p>Lower segments are walked one listing page at a time: first those above the listing bound
   * (the archived snapshot or last replicated backup this leader knows about), and only once a
   * query needs coverage below it, the older history.
   */
  private static final class SegmentTailAnalyzer {

    private final ObjectStore objectStore;
    private final UUID historyId;
    private final long requiredIndex;
    private final AscendingSegments segmentsEndingFromRequiredIndex;
    private final DescendingSegments segmentsEndingBelowRequiredIndex;
    private final List<ScannedSegment> contiguousSegments = new ArrayList<>();

    private @Nullable IndexedSegment unconnectedLowerSegment;
    private boolean foundTop;
    private boolean exhausted;
    private long coveredStart;
    private OptionalLong earliestCoveredPosition = OptionalLong.empty();

    private SegmentTailAnalyzer(
        final ObjectStore objectStore,
        final UUID historyId,
        final long requiredIndex,
        final AscendingSegments segmentsEndingFromRequiredIndex,
        final DescendingSegments segmentsEndingBelowRequiredIndex) {
      this.objectStore = objectStore;
      this.historyId = historyId;
      this.requiredIndex = requiredIndex;
      this.segmentsEndingFromRequiredIndex = segmentsEndingFromRequiredIndex;
      this.segmentsEndingBelowRequiredIndex = segmentsEndingBelowRequiredIndex;
      coveredStart = requiredIndex + 1L;
    }

    static SegmentTailAnalyzer open(
        final ObjectStore objectStore,
        final LogId logId,
        final UUID historyId,
        final long requiredIndex,
        final long listingStartIndex) {
      final String segmentsPrefix = logId.segmentsPrefix(historyId);
      final String lastKeyBelowRequiredIndex =
          greatestKeyEndingAt(logId, historyId, requiredIndex - 1L);
      final var segmentsEndingFromRequiredIndex =
          new AscendingSegments(objectStore, segmentsPrefix, lastKeyBelowRequiredIndex);
      if (segmentsEndingFromRequiredIndex.peek() == null) {
        throw new IllegalStateException(
            "No uploaded segment in object store reaches required checkpoint index %d"
                .formatted(requiredIndex));
      }
      final long boundIndex = Math.min(listingStartIndex, requiredIndex);
      final @Nullable String listingBound =
          boundIndex > 1L ? greatestKeyEndingAt(logId, historyId, boundIndex - 1L) : null;
      return new SegmentTailAnalyzer(
          objectStore,
          historyId,
          requiredIndex,
          segmentsEndingFromRequiredIndex,
          new DescendingSegments(
              objectStore, segmentsPrefix, listingBound, lastKeyBelowRequiredIndex));
    }

    /** The greatest possible key of a segment ending at {@code lastIndex}. */
    private static String greatestKeyEndingAt(
        final LogId logId, final UUID historyId, final long lastIndex) {
      return new BackupSegmentKey(logId, historyId, lastIndex, "ffffffffffff").key();
    }

    boolean coversFrom(final long requiredStartIndex) {
      extendToIndex(requiredStartIndex);
      return foundTop && coveredStart <= requiredStartIndex;
    }

    long coveredStart() {
      return coveredStart;
    }

    OptionalLong earliestCoveredPosition() {
      return earliestCoveredPosition;
    }

    void extendUntilPositionOrBeginning(final long minIndexToCover, final long requiredPosition) {
      while (!exhausted) {
        final boolean indexSatisfied = foundTop && coveredStart <= minIndexToCover;
        final boolean positionSatisfied =
            earliestCoveredPosition.isPresent()
                && earliestCoveredPosition.getAsLong() <= requiredPosition;
        if (indexSatisfied && (positionSatisfied || coveredStart <= 1L)) {
          break;
        }
        scanNextCandidate();
      }
    }

    /** Earliest record position in the contiguous segments retained from {@code startIndex}. */
    OptionalLong earliestPositionCoveringFrom(final long startIndex) {
      extendToIndex(startIndex);
      OptionalLong earliest = OptionalLong.empty();
      for (final ScannedSegment seg : contiguousSegments) {
        final var positions = seg.footer().positions();
        if (seg.footer().indices().last() >= startIndex && positions.isPresent()) {
          final long first = positions.get().first();
          earliest =
              earliest.isPresent() && earliest.getAsLong() <= first
                  ? earliest
                  : OptionalLong.of(first);
        }
      }
      return earliest;
    }

    List<String> segmentKeysCoveringFrom(final long startIndex) {
      extendToIndex(startIndex);
      return contiguousSegmentKeys(seg -> seg.footer().indices().last() >= startIndex);
    }

    List<String> segmentKeysSincePositionOrIndex(
        final long previousBackupPosition, final long standaloneStartIndex) {
      // The highest segment whose records all lie at or before previousBackupPosition, and every
      // segment ending at or before it, only carry records the previous backup already replicated.
      long replicatedUpToIndex = Long.MIN_VALUE;
      for (final ScannedSegment seg : contiguousSegments) {
        final var positions = seg.footer().positions();
        if (positions.isPresent() && positions.get().last() <= previousBackupPosition) {
          replicatedUpToIndex = Math.max(replicatedUpToIndex, seg.footer().indices().last());
        }
      }
      final long boundary = replicatedUpToIndex;
      return contiguousSegmentKeys(
          seg ->
              seg.footer().indices().last() >= standaloneStartIndex
                  || seg.footer().indices().last() > boundary);
    }

    private List<String> contiguousSegmentKeys(final Predicate<ScannedSegment> needed) {
      return contiguousSegments.stream()
          .filter(needed)
          .sorted(Comparator.comparingLong(seg -> seg.footer().indices().last()))
          .map(seg -> seg.object().key())
          .toList();
    }

    private void extendToIndex(final long targetLowerIndex) {
      while (!exhausted && (!foundTop || coveredStart > targetLowerIndex)) {
        scanNextCandidate();
      }
    }

    /** Reads the footer of the next candidate that could extend the coverage downwards. */
    private void scanNextCandidate() {
      if (!foundTop) {
        final @Nullable IndexedSegment top = segmentsEndingFromRequiredIndex.next();
        if (top == null) {
          exhausted = true;
          return;
        }
        final @Nullable BackupSegmentFooter footer = readValidatedFooter(top);
        if (footer != null && footer.indices().first() <= requiredIndex) {
          foundTop = true;
          coveredStart = footer.indices().first();
          addContiguous(top, footer);
        }
        return;
      }

      final @Nullable IndexedSegment lower =
          unconnectedLowerSegment != null
              ? unconnectedLowerSegment
              : segmentsEndingBelowRequiredIndex.next();
      unconnectedLowerSegment = null;
      if (lower != null && lower.lastIndex() >= coveredStart - 1L) {
        final @Nullable BackupSegmentFooter footer = readValidatedFooter(lower);
        if (footer != null) {
          coveredStart = Math.min(coveredStart, footer.indices().first());
          addContiguous(lower, footer);
        }
        return;
      }

      // No lower segment reaches the covered range; one ending after the required index may still
      // start lower and bridge the gap, after which the unconnected lower segment is tried again.
      unconnectedLowerSegment = lower;
      final @Nullable IndexedSegment later = segmentsEndingFromRequiredIndex.next();
      if (later == null) {
        exhausted = true;
        return;
      }
      final @Nullable BackupSegmentFooter footer = readValidatedFooter(later);
      if (footer != null && footer.indices().first() < coveredStart) {
        coveredStart = footer.indices().first();
        addContiguous(later, footer);
      }
    }

    private void addContiguous(final IndexedSegment seg, final BackupSegmentFooter footer) {
      contiguousSegments.add(new ScannedSegment(seg.object(), footer));
      if (footer.positions().isPresent()) {
        final long firstPos = footer.positions().get().first();
        earliestCoveredPosition =
            earliestCoveredPosition.isPresent()
                ? OptionalLong.of(Math.min(earliestCoveredPosition.getAsLong(), firstPos))
                : OptionalLong.of(firstPos);
      }
    }

    /**
     * Reads the footer of {@code seg}, or returns {@code null} if the object disappeared, is
     * unreadable, or its footer does not belong to the listed key.
     */
    private @Nullable BackupSegmentFooter readValidatedFooter(final IndexedSegment seg) {
      final StoredObject object = seg.object();
      if (object.size() < BackupSegmentFooter.LENGTH) {
        LOG.warn("Ignoring truncated segment '{}' ({} bytes)", object.key(), object.size());
        return null;
      }
      final Optional<byte[]> tail =
          objectStore.getRange(
              object.key(), object.size() - BackupSegmentFooter.LENGTH, BackupSegmentFooter.LENGTH);
      if (tail.isEmpty()) {
        LOG.debug("Ignoring segment '{}' that disappeared during backup", object.key());
        return null;
      }
      final BackupSegmentFooter footer;
      try {
        footer = BackupSegmentFooter.decode(tail.get());
      } catch (final IOException e) {
        LOG.warn("Ignoring segment '{}' with unreadable footer", object.key(), e);
        return null;
      }
      if (!footer.historyId().equals(historyId) || footer.indices().last() != seg.lastIndex()) {
        LOG.warn(
            "Ignoring segment '{}' whose footer does not match its key (history={}, lastIndex={})",
            object.key(),
            footer.historyId(),
            footer.indices().last());
        return null;
      }
      return footer;
    }
  }

  /** Segments listed after a key in ascending key order, one listing page at a time. */
  private static final class AscendingSegments {

    private final ObjectStore objectStore;
    private final String segmentsPrefix;
    private final ArrayDeque<IndexedSegment> page = new ArrayDeque<>();
    private String startAfter;
    private boolean listedAll;

    private AscendingSegments(
        final ObjectStore objectStore, final String segmentsPrefix, final String startAfter) {
      this.objectStore = objectStore;
      this.segmentsPrefix = segmentsPrefix;
      this.startAfter = startAfter;
    }

    @Nullable IndexedSegment peek() {
      while (page.isEmpty() && !listedAll) {
        final List<StoredObject> listed =
            objectStore.list(segmentsPrefix, startAfter, LIST_PAGE_SIZE);
        listedAll = listed.size() < LIST_PAGE_SIZE;
        if (!listed.isEmpty()) {
          startAfter = listed.getLast().key();
        }
        for (final StoredObject obj : listed) {
          BackupSegmentKey.tryParse(obj.key())
              .ifPresent(key -> page.addLast(new IndexedSegment(obj, key.lastIndex())));
        }
      }
      return page.peekFirst();
    }

    @Nullable IndexedSegment next() {
      peek();
      return page.pollFirst();
    }
  }

  /**
   * Segments up to a key in descending key order, holding one listing page at a time. Listing only
   * goes forward, so each key range is first listed to record where its pages start, and then its
   * pages are listed again from the highest down. The range above the listing bound is walked
   * first, and the older history below it only once a caller asks for more.
   */
  private static final class DescendingSegments {

    private final ObjectStore objectStore;
    private final String segmentsPrefix;
    private final ArrayDeque<KeyRange> remainingRanges = new ArrayDeque<>();
    private final List<@Nullable String> remainingPageStarts = new ArrayList<>();
    private final ArrayDeque<IndexedSegment> page = new ArrayDeque<>();
    private @Nullable String upperInclusive;

    private DescendingSegments(
        final ObjectStore objectStore,
        final String segmentsPrefix,
        final @Nullable String listingBound,
        final String upperInclusive) {
      this.objectStore = objectStore;
      this.segmentsPrefix = segmentsPrefix;
      remainingRanges.addLast(new KeyRange(listingBound, upperInclusive));
      if (listingBound != null) {
        remainingRanges.addLast(new KeyRange(null, listingBound));
      }
    }

    @Nullable IndexedSegment next() {
      while (page.isEmpty()) {
        if (!remainingPageStarts.isEmpty()) {
          listPage(remainingPageStarts.removeLast());
        } else if (!remainingRanges.isEmpty()) {
          recordPageStarts(remainingRanges.removeFirst());
        } else {
          return null;
        }
      }
      return page.pollLast();
    }

    private void recordPageStarts(final KeyRange range) {
      upperInclusive = range.upperInclusive();
      @Nullable String startAfter = range.lowerExclusive();
      while (true) {
        final List<StoredObject> listed =
            objectStore.list(segmentsPrefix, startAfter, LIST_PAGE_SIZE);
        if (listed.isEmpty() || listed.getFirst().key().compareTo(range.upperInclusive()) > 0) {
          return;
        }
        remainingPageStarts.add(startAfter);
        if (listed.size() < LIST_PAGE_SIZE
            || listed.getLast().key().compareTo(range.upperInclusive()) >= 0) {
          return;
        }
        startAfter = listed.getLast().key();
      }
    }

    /**
     * Lists the keys after {@code startAfter} that were not walked yet, i.e. up to the upper key.
     */
    private void listPage(final @Nullable String startAfter) {
      final @Nullable String upper = upperInclusive;
      upperInclusive = startAfter;
      if (upper == null) {
        return;
      }
      @Nullable String listFrom = startAfter;
      while (true) {
        final List<StoredObject> listed =
            objectStore.list(segmentsPrefix, listFrom, LIST_PAGE_SIZE);
        for (final StoredObject obj : listed) {
          if (obj.key().compareTo(upper) > 0) {
            return;
          }
          BackupSegmentKey.tryParse(obj.key())
              .ifPresent(key -> page.addLast(new IndexedSegment(obj, key.lastIndex())));
        }
        if (listed.size() < LIST_PAGE_SIZE) {
          return;
        }
        listFrom = listed.getLast().key();
      }
    }

    private record KeyRange(@Nullable String lowerExclusive, String upperInclusive) {}
  }

  /** Lists the complete archived snapshots of a preparation at most once, and only if needed. */
  private final class ArchivedSnapshots {

    private final LogId logId;
    private @Nullable List<ArchivedSnapshot> listed;

    private ArchivedSnapshots(final LogId logId) {
      this.logId = logId;
    }

    List<ArchivedSnapshot> get() {
      if (listed == null) {
        listed = snapshotArchive.listComplete(logId);
      }
      return listed;
    }
  }

  private final class Preparation implements PrepareHandle {

    private final BackupIdentifier backupId;
    private final BackupDescriptor descriptor;
    private final Object lock = new Object();
    private final CompletableFuture<PreparedBackup> result = new CompletableFuture<>();
    private final CompletableFuture<Void> checkpointCommitted = new CompletableFuture<>();
    private final CompletableFuture<Void> workerExited = new CompletableFuture<>();
    private final List<CompletableFuture<Void>> pendingReleases = new ArrayList<>();

    private boolean cancelled;
    private boolean flushing;
    private boolean workerSubmitted;
    private boolean workerStarted;
    private @Nullable CompletableFuture<Long> commitFuture;
    private @Nullable WorkerTask workerTask;
    private @Nullable Thread workerThread;

    private Preparation(final BackupIdentifier backupId, final BackupDescriptor descriptor) {
      this.backupId = backupId;
      this.descriptor = descriptor;
    }

    void start() {
      final CompletableFuture<Long> awaitingCommit;
      try {
        awaitingCommit =
            Objects.requireNonNull(
                commitAwaiter.awaitCommitIndexForPosition(descriptor.checkpointPosition()),
                "commitAwaiter returned null future");
      } catch (final Throwable t) {
        failBeforeWorker(t);
        return;
      }

      final boolean alreadyCancelled;
      synchronized (lock) {
        alreadyCancelled = cancelled;
        if (!alreadyCancelled) {
          commitFuture = awaitingCommit;
        }
      }
      if (alreadyCancelled) {
        awaitingCommit.cancel(true);
        workerExited.complete(null);
        return;
      }

      awaitingCommit.whenComplete(
          (committedIndex, commitErr) -> {
            synchronized (lock) {
              commitFuture = null;
              if (cancelled) {
                return;
              }
            }
            if (commitErr != null) {
              failBeforeWorker(unwrapCompletionException(commitErr));
              return;
            }
            checkpointCommitted.complete(null);
            final long targetIndex = Math.max(0L, committedIndex);
            flushLogUpTo(targetIndex);
          });
    }

    /**
     * Starts the log flush unless a {@link #checkpointCommitted()} listener already cancelled the
     * preparation. While the flush runs, cancellation leaves completing {@link #workerExited()} to
     * the flush callback, so it never completes before the flush it started has settled.
     */
    private void flushLogUpTo(final long targetIndex) {
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        flushing = true;
      }

      final ActorFuture<LogUploader.UploadResult> flushFuture;
      try {
        flushFuture =
            Objects.requireNonNull(
                logFlusher.uploadUpTo(targetIndex), "logFlusher returned null future");
      } catch (final Throwable t) {
        synchronized (lock) {
          flushing = false;
        }
        failBeforeWorker(t);
        return;
      }

      // Not the calling actor: if it closes before the flush completes, an actor-bound callback
      // would be discarded and workerExited() would never complete.
      flushFuture.onComplete(
          (uploadResult, flushErr) -> {
            final boolean wasCancelled;
            synchronized (lock) {
              flushing = false;
              wasCancelled = cancelled;
            }
            if (wasCancelled) {
              workerExited.complete(null);
              return;
            }
            if (flushErr != null) {
              failBeforeWorker(flushErr);
              return;
            }
            submitWorker(targetIndex, uploadResult);
          },
          Runnable::run);
    }

    private void submitWorker(final long targetIndex, final LogUploader.UploadResult uploadResult) {
      final var task = new WorkerTask(() -> runWorker(targetIndex, uploadResult));
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        workerSubmitted = true;
        workerTask = task;
      }
      try {
        workerExecutor.execute(task);
      } catch (final Throwable t) {
        synchronized (lock) {
          workerTask = null;
        }
        result.completeExceptionally(t);
        workerExited.complete(null);
      }
    }

    private void runWorker(final long targetIndex, final LogUploader.UploadResult uploadResult) {
      synchronized (lock) {
        if (cancelled) {
          result.completeExceptionally(new CancellationException("Streaming backup cancelled"));
          return;
        }
        workerStarted = true;
        workerThread = Thread.currentThread();
      }
      try {
        final PreparedBackup prepared =
            finalizeOnWorker(backupId, descriptor, targetIndex, uploadResult, this::trackRelease);
        result.complete(prepared);
      } catch (final Throwable t) {
        result.completeExceptionally(t);
      } finally {
        final List<CompletableFuture<Void>> releases;
        synchronized (lock) {
          workerThread = null;
          workerTask = null;
          releases = List.copyOf(pendingReleases);
        }
        // Clear any interrupt flag before the executor reuses this worker thread.
        Thread.interrupted();
        CompletableFuture.allOf(releases.toArray(CompletableFuture[]::new))
            .whenComplete((ignored, error) -> workerExited.complete(null));
      }
    }

    private void trackRelease(final CompletableFuture<Void> release) {
      synchronized (lock) {
        pendingReleases.add(release);
      }
    }

    private void failBeforeWorker(final Throwable error) {
      checkpointCommitted.completeExceptionally(error);
      result.completeExceptionally(error);
      workerExited.complete(null);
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
      final CompletableFuture<Long> toCancelCommit;
      final WorkerTask toCancelTask;
      final boolean completeImmediately;
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        cancelled = true;
        toCancelCommit = commitFuture;
        commitFuture = null;
        toCancelTask = workerTask;
        if (workerThread != null) {
          // Interrupt under lock so we can never interrupt a reused executor thread after
          // runWorker finishes and clears workerThread.
          workerThread.interrupt();
        }
        completeImmediately = !workerSubmitted && !flushing;
      }
      final var cancellation = new CancellationException("Streaming backup cancelled");
      checkpointCommitted.completeExceptionally(cancellation);
      result.completeExceptionally(cancellation);
      if (toCancelCommit != null) {
        toCancelCommit.cancel(true);
      }
      if (toCancelTask != null) {
        toCancelTask.cancel(false);
      }
      if (completeImmediately) {
        workerExited.complete(null);
      }
    }

    private final class WorkerTask extends FutureTask<Void> {

      private WorkerTask(final Runnable runnable) {
        super(runnable, null);
      }

      @Override
      protected void done() {
        if (isCancelled()) {
          result.completeExceptionally(new CancellationException("Streaming backup cancelled"));
        }
        final boolean shouldCompleteExited;
        synchronized (lock) {
          // If the worker already entered runWorker(), its finally block owns completing
          // workerExited after all I/O and snapshot reservation releases settle. If this task was
          // cancelled or discarded by executor close before starting, complete workerExited here.
          shouldCompleteExited = !workerStarted;
          if (shouldCompleteExited) {
            workerTask = null;
          }
        }
        if (shouldCompleteExited) {
          workerExited.complete(null);
        }
      }
    }
  }

  private record IndexedSegment(StoredObject object, long lastIndex) {}

  private record ScannedSegment(StoredObject object, BackupSegmentFooter footer) {}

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

  /** Flushes continuous log uploads through at least {@code targetIndex}. */
  @FunctionalInterface
  public interface LogFlusher {
    ActorFuture<LogUploader.UploadResult> uploadUpTo(long targetIndex);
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

    CompletableFuture<Void> workerExited();

    void cancel();
  }

  /**
   * Prepared lightweight manifest-only backup and its confirmation metadata.
   *
   * @param contiguousWithBackupPosition checkpoint position of the previous backup the uploaded log
   *     was verified to continue without a gap, or {@code -1} if continuity was not verified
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

  /** Collects asynchronous snapshot reservation releases a preparation awaits before exiting. */
  @FunctionalInterface
  private interface ReleaseTracker {
    void track(CompletableFuture<Void> release);
  }
}
