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

  public StreamingBackupCoordinator(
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

    final var segmentTail =
        SegmentTailAnalyzer.open(
            objectStore,
            logId,
            history.historyId(),
            requiredIndex,
            listingStartIndex(cachedSnapshot, replicated, requiredIndex));
    final @Nullable SnapshotManifest selectedSnapshot =
        selectOrUploadSnapshot(
            logId,
            history,
            checkpointPosition,
            requiredIndex,
            segmentTail,
            cachedSnapshot,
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
   * Without either hint, listing starts at the beginning of the history.
   */
  private static long listingStartIndex(
      final Optional<SnapshotManifest> cachedSnapshot,
      final @Nullable ReplicatedInterval replicated,
      final long requiredIndex) {
    long start = Long.MAX_VALUE;
    if (cachedSnapshot.isPresent()) {
      start = Math.min(start, cachedSnapshot.get().index() + 1L);
    }
    if (replicated != null) {
      start = Math.min(start, replicated.lastIndex() + 1L);
    }
    if (start == Long.MAX_VALUE) {
      return 1L;
    }
    return Math.max(1L, Math.min(start, requiredIndex));
  }

  private @Nullable SnapshotManifest selectOrUploadSnapshot(
      final LogId logId,
      final HistoryInfo history,
      final long checkpointPosition,
      final long requiredIndex,
      final SegmentTailAnalyzer segmentTail,
      final Optional<SnapshotManifest> cachedSnapshot,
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
    final List<ArchivedSnapshot> archived = snapshotArchive.listComplete(logId);
    for (final ArchivedSnapshot candidate : archived) {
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
        if (snapshotUploader != null) {
          snapshotUploader.recordUploadedExternally(uploadResult, elapsed);
        }
        LOG.debug(
            "Uploaded local snapshot {} on demand for partition {} backup",
            localSnapshot.getId(),
            partitionId);
        return uploadResult.manifest();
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
    // inspect the proven gap-free suffix ending at requiredIndex back to previousBackupPosition + 1
    // so both contiguity (even after a prior gap was already isolated by an earlier backup) and
    // intervening replication dependencies are determined from object-store ground truth.
    final long requiredNextPosition = previousBackupPosition + 1L;
    segmentTail.extendUntilPositionOrBeginning(standaloneStartIndex, requiredNextPosition);

    final OptionalLong earliestCoveredPos = segmentTail.earliestCoveredPosition();
    final boolean contiguous;
    if (earliestCoveredPos.isPresent()) {
      contiguous = earliestCoveredPos.getAsLong() <= requiredNextPosition;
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
   * Incrementally scans {@code .seg} footers backwards from the covering tail at {@code
   * requiredIndex}, computing the exact maximal gap-free index suffix {@code [coveredStart,
   * requiredIndex]} without reading footers past what each query needs.
   *
   * <p>Listing starts after a lower index bound (the archived snapshot or last replicated backup
   * this leader already knows about) and only lists the older part of the history once a query
   * needs coverage below that bound.
   */
  private static final class SegmentTailAnalyzer {

    private final ObjectStore objectStore;
    private final String segmentsPrefix;
    private final long requiredIndex;
    private final @Nullable String listingStartAfter;
    private final List<ScannedSegment> contiguousSegments = new ArrayList<>();

    private List<IndexedSegment> segments;
    private boolean olderSegmentsListed;
    private int nextScanIndex;
    private boolean foundTop;
    private boolean gapHit;
    private long coveredStart;
    private OptionalLong earliestCoveredPosition = OptionalLong.empty();

    private SegmentTailAnalyzer(
        final ObjectStore objectStore,
        final String segmentsPrefix,
        final List<IndexedSegment> segments,
        final long requiredIndex,
        final @Nullable String listingStartAfter) {
      this.objectStore = objectStore;
      this.segmentsPrefix = segmentsPrefix;
      this.segments = segments;
      this.requiredIndex = requiredIndex;
      this.listingStartAfter = listingStartAfter;
      olderSegmentsListed = listingStartAfter == null;
      nextScanIndex = segments.size() - 1;
      coveredStart = requiredIndex + 1L;
    }

    static SegmentTailAnalyzer open(
        final ObjectStore objectStore,
        final LogId logId,
        final UUID historyId,
        final long requiredIndex,
        final long listingStartIndex) {
      final String segmentsPrefix = logId.segmentsPrefix(historyId);
      // The greatest possible key of a segment ending at listingStartIndex - 1, so listing resumes
      // with the first segment that can contain listingStartIndex.
      final @Nullable String startAfter =
          listingStartIndex > 1L
              ? new BackupSegmentKey(logId, historyId, listingStartIndex - 1L, "ffffffffffff").key()
              : null;
      final List<IndexedSegment> listed = new ArrayList<>();
      long coveringLastIndex = -1L;
      String pageStartAfter = startAfter;

      while (true) {
        final List<StoredObject> page =
            objectStore.list(segmentsPrefix, pageStartAfter, LIST_PAGE_SIZE);
        if (page.isEmpty()) {
          break;
        }
        boolean pastRequiredRange = false;
        for (final StoredObject obj : page) {
          final Optional<BackupSegmentKey> parsed = BackupSegmentKey.tryParse(obj.key());
          if (parsed.isEmpty()) {
            continue;
          }
          final long segLastIndex = parsed.get().lastIndex();
          if (coveringLastIndex >= 0L && segLastIndex > coveringLastIndex) {
            pastRequiredRange = true;
            break;
          }
          listed.add(new IndexedSegment(obj, segLastIndex));
          if (coveringLastIndex < 0L && segLastIndex >= requiredIndex) {
            coveringLastIndex = segLastIndex;
          }
        }
        if (pastRequiredRange || page.size() < LIST_PAGE_SIZE) {
          break;
        }
        pageStartAfter = page.getLast().key();
      }

      if (coveringLastIndex < 0L) {
        final long latestListedIndex = listed.isEmpty() ? 0L : listed.getLast().lastIndex();
        throw new IllegalStateException(
            "Uploaded segments in object store reach index %d, below required checkpoint index %d"
                .formatted(latestListedIndex, requiredIndex));
      }
      return new SegmentTailAnalyzer(
          objectStore, segmentsPrefix, listed, requiredIndex, startAfter);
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
      while (!gapHit) {
        final boolean indexSatisfied = foundTop && coveredStart <= minIndexToCover;
        final boolean positionSatisfied =
            earliestCoveredPosition.isPresent()
                && earliestCoveredPosition.getAsLong() <= requiredPosition;
        if ((indexSatisfied && (positionSatisfied || coveredStart <= 1L))
            || !hasUnscannedSegment()) {
          break;
        }
        stepBackward();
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
      final List<String> keys = new ArrayList<>();
      for (int i = contiguousSegments.size() - 1; i >= 0; i--) {
        final ScannedSegment seg = contiguousSegments.get(i);
        if (seg.footer().indices().last() >= startIndex) {
          keys.add(seg.object().key());
        }
      }
      return keys;
    }

    List<String> segmentKeysSincePositionOrIndex(
        final long previousBackupPosition, final long standaloneStartIndex) {
      // Find the earliest contiguous segment whose entries extend past previousBackupPosition
      // (or cover standaloneStartIndex). Any segment strictly before that boundary only carries
      // records already replicated by previousBackupPosition.
      int boundaryCursor = contiguousSegments.size();
      for (int i = 0; i < contiguousSegments.size(); i++) {
        final ScannedSegment seg = contiguousSegments.get(i);
        final var positions = seg.footer().positions();
        if (positions.isPresent() && positions.get().last() <= previousBackupPosition) {
          boundaryCursor = i;
          break;
        }
      }

      final List<String> keys = new ArrayList<>();
      for (int i = contiguousSegments.size() - 1; i >= 0; i--) {
        final ScannedSegment seg = contiguousSegments.get(i);
        final boolean neededForStandalone = seg.footer().indices().last() >= standaloneStartIndex;
        final boolean neededAfterPreviousBackup = i < boundaryCursor;
        if (neededForStandalone || neededAfterPreviousBackup) {
          keys.add(seg.object().key());
        }
      }
      return keys;
    }

    private void extendToIndex(final long targetLowerIndex) {
      while (!gapHit && (!foundTop || coveredStart > targetLowerIndex) && hasUnscannedSegment()) {
        stepBackward();
      }
    }

    /**
     * Returns whether another listed segment can be scanned, listing the segments below the initial
     * listing bound the first time the scan needs to go past it.
     */
    private boolean hasUnscannedSegment() {
      if (nextScanIndex >= 0) {
        return true;
      }
      if (olderSegmentsListed) {
        return false;
      }
      olderSegmentsListed = true;
      final List<IndexedSegment> older = listOlderSegments();
      if (older.isEmpty()) {
        return false;
      }
      // Every segment listed so far was already scanned, so only the older ones remain to scan.
      segments = older;
      nextScanIndex = older.size() - 1;
      return true;
    }

    private List<IndexedSegment> listOlderSegments() {
      final String bound = Objects.requireNonNull(listingStartAfter, "listingStartAfter");
      final List<IndexedSegment> older = new ArrayList<>();
      String pageStartAfter = null;
      while (true) {
        final List<StoredObject> page =
            objectStore.list(segmentsPrefix, pageStartAfter, LIST_PAGE_SIZE);
        for (final StoredObject obj : page) {
          if (obj.key().compareTo(bound) > 0) {
            return older;
          }
          BackupSegmentKey.tryParse(obj.key())
              .ifPresent(key -> older.add(new IndexedSegment(obj, key.lastIndex())));
        }
        if (page.size() < LIST_PAGE_SIZE) {
          return older;
        }
        pageStartAfter = page.getLast().key();
      }
    }

    private void stepBackward() {
      final IndexedSegment seg = segments.get(nextScanIndex);
      if (!foundTop) {
        if (seg.lastIndex() < requiredIndex) {
          gapHit = true;
          return;
        }
      } else if (seg.lastIndex() < coveredStart - 1L) {
        // segments is ordered ascending by lastIndex, so no earlier segment can reach
        // coveredStart - 1.
        gapHit = true;
        return;
      }

      nextScanIndex--;
      final BackupSegmentFooter footer = readFooter(seg.object());
      final long segFirst = footer.indices().first();
      final long segLast = footer.indices().last();
      if (!foundTop) {
        if (segLast < requiredIndex) {
          gapHit = true;
          return;
        }
        foundTop = true;
        coveredStart = segFirst;
      } else {
        if (segLast < coveredStart - 1L) {
          gapHit = true;
          return;
        }
        coveredStart = Math.min(coveredStart, segFirst);
      }

      contiguousSegments.add(new ScannedSegment(seg.object(), footer));
      if (footer.positions().isPresent()) {
        final long firstPos = footer.positions().get().first();
        earliestCoveredPosition =
            earliestCoveredPosition.isPresent()
                ? OptionalLong.of(Math.min(earliestCoveredPosition.getAsLong(), firstPos))
                : OptionalLong.of(firstPos);
      }
    }

    private BackupSegmentFooter readFooter(final StoredObject segmentObject) {
      final long offset = Math.max(0L, segmentObject.size() - BackupSegmentFooter.LENGTH);
      final int length = (int) (segmentObject.size() - offset);
      final byte[] tail =
          objectStore
              .getRange(segmentObject.key(), offset, length)
              .orElseThrow(
                  () ->
                      new UncheckedIOException(
                          new IOException(
                              "Segment object disappeared during backup: " + segmentObject.key())));
      try {
        return BackupSegmentFooter.decode(tail);
      } catch (final IOException e) {
        throw new UncheckedIOException("Failed to decode footer of " + segmentObject.key(), e);
      }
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

    private void flushLogUpTo(final long targetIndex) {
      final ActorFuture<LogUploader.UploadResult> flushFuture;
      try {
        flushFuture =
            Objects.requireNonNull(
                logFlusher.uploadUpTo(targetIndex), "logFlusher returned null future");
      } catch (final Throwable t) {
        failBeforeWorker(t);
        return;
      }

      flushFuture.onComplete(
          (uploadResult, flushErr) -> {
            synchronized (lock) {
              if (cancelled) {
                return;
              }
            }
            if (flushErr != null) {
              failBeforeWorker(flushErr);
              return;
            }
            submitWorker(targetIndex, uploadResult);
          });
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
        completeImmediately = !workerSubmitted;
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
