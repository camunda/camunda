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
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BoundedVirtualThreadExecutor;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.log.BackupLogView.UploadedSegment;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.PositionRange;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.SnapshotUploader;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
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
import java.util.HashSet;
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
 *   <li>Proves with {@link BackupLogView} which uploaded segments cover the log without a gap and
 *       selects the newest complete snapshot preceding {@code checkpointPosition} whose log tail
 *       {@code [snapshot.index() + 1, targetIndex]} is provably gap-free (falling back to reserving
 *       and uploading a qualifying local snapshot, coalesced with {@link SnapshotUploader} via
 *       {@link SnapshotArchive}).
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

  private final int partitionId;
  private final ObjectStore objectStore;
  private final BackupLogView backupLogView;
  private final SnapshotArchive snapshotArchive;
  private final PersistedSnapshotStore snapshotStore;
  private final HistorySupplier historySupplier;
  private final UploadProgress uploadProgress;
  private final CommitAwaiter commitAwaiter;
  private final LogFlushGate logFlushGate;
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
    // footers are read on the worker, so no store read outlives a cancelled preparation
    backupLogView = new BackupLogView(objectStore, Runnable::run);
    this.snapshotArchive = Objects.requireNonNull(snapshotArchive, "snapshotArchive");
    this.snapshotStore = Objects.requireNonNull(snapshotStore, "snapshotStore");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.uploadProgress = Objects.requireNonNull(uploadProgress, "uploadProgress");
    this.commitAwaiter = Objects.requireNonNull(commitAwaiter, "commitAwaiter");
    logFlushGate = new LogFlushGate(Objects.requireNonNull(logFlusher, "logFlusher"));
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
   *
   * <p>{@code descriptor.firstLogPosition()} is not the backup's own first log position: as {@code
   * CheckpointCreateProcessor} creates the descriptor with {@link
   * BackupDescriptorImpl#from(io.camunda.zeebe.protocol.record.Record, long, int)}, it holds the
   * checkpoint position of the previous confirmed backup, or a non-positive value if there is none.
   * The prepared backup's descriptor carries its own first log position instead.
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
   * was selected, the snapshot has index {@code 0} (retaining the log from index {@code 1}), or it
   * records no exported position ({@code minExportedPosition} {@code 0}, for example because an
   * exporter has not exported anything yet), so its exporters may need the log from the start.
   */
  public static long computeFirstLogPosition(final @Nullable SnapshotManifest snapshot) {
    if (snapshot == null || snapshot.index() <= 0L) {
      return 1L;
    }
    final long processed = snapshot.processedPosition();
    final long minExported = snapshot.minExportedPosition();
    if (minExported == 0L) {
      return 1L;
    }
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
   *
   * <p>Fails if the uploaded log starts past the record right after the snapshot's minimum exported
   * position: a restored partition's exporters resume from that record and fail to recover if the
   * restored log does not hold it.
   */
  private static long firstLogPositionCoveredByUploadedLog(
      final BackupIdentifier backupId,
      final @Nullable SnapshotManifest snapshot,
      final UploadedTail segmentTail,
      final long standaloneStartIndex) {
    final long candidate =
        computeFirstLogPosition(
            snapshot, segmentTail.earliestPositionCoveringFrom(standaloneStartIndex));
    segmentTail.extendUntilPosition(candidate);
    final OptionalLong earliestUploaded = segmentTail.earliestCoveredPosition();
    if (snapshot != null) {
      requireExportersRecoverable(backupId, snapshot, earliestUploaded);
    }
    if (earliestUploaded.isEmpty() || earliestUploaded.getAsLong() <= 0L) {
      return candidate;
    }
    return Math.max(candidate, earliestUploaded.getAsLong());
  }

  private static void requireExportersRecoverable(
      final BackupIdentifier backupId,
      final SnapshotManifest snapshot,
      final OptionalLong earliestUploaded) {
    final long minExported = snapshot.minExportedPosition();
    if (minExported <= 0L || minExported == Long.MAX_VALUE) {
      return;
    }
    if (earliestUploaded.isEmpty() || earliestUploaded.getAsLong() > minExported + 1L) {
      throw new IllegalStateException(
          "Uploaded segments for backup %s start at position %s, past snapshot %s minimum exported position %d + 1; restoring this backup would fail exporter recovery"
              .formatted(
                  backupId,
                  earliestUploaded.isPresent() ? earliestUploaded.getAsLong() : "<none>",
                  snapshot.snapshotId(),
                  minExported));
    }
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
    final var eligible = new EligibleSnapshots(logId, history.historyId(), checkpointPosition);
    final Optional<SnapshotManifest> cachedSnapshot = cachedEligibleSnapshot(eligible);

    final var segmentTail = new UploadedTail(logId, history.historyId(), requiredIndex);
    final @Nullable SnapshotManifest selectedSnapshot =
        selectOrUploadSnapshot(
            logId,
            history,
            checkpointPosition,
            requiredIndex,
            segmentTail,
            cachedSnapshot,
            eligible,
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
        firstLogPositionCoveredByUploadedLog(
            backupId, selectedSnapshot, segmentTail, standaloneStartIndex);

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
          segmentTail.segmentKeysSincePositionOrIndex(firstLogPosition, standaloneStartIndex));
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
        backup,
        firstLogPosition,
        resolved.contiguous() ? previousBackupPosition : CheckpointRecord.NOT_CONTIGUOUS);
  }

  private Optional<SnapshotManifest> cachedEligibleSnapshot(final EligibleSnapshots eligible) {
    if (snapshotUploader == null) {
      return Optional.empty();
    }
    return snapshotUploader.latestUploaded().filter(eligible);
  }

  private @Nullable SnapshotManifest selectOrUploadSnapshot(
      final LogId logId,
      final HistoryInfo history,
      final long checkpointPosition,
      final long requiredIndex,
      final UploadedTail segmentTail,
      final Optional<SnapshotManifest> cachedSnapshot,
      final EligibleSnapshots eligible,
      final ReleaseTracker releases) {
    final UUID historyId = history.historyId();

    // Fast path: background SnapshotUploader already archived a qualifying snapshot with a complete
    // uploaded log tail.
    if (cachedSnapshot.isPresent()
        && snapshotCoversTail(cachedSnapshot.get().index(), requiredIndex, segmentTail)
        && snapshotArchive.getManifest(logId, cachedSnapshot.get().snapshotId()).isPresent()) {
      return cachedSnapshot.get();
    }

    // Archive scan: reuse the newest complete archived snapshot preceding checkpointPosition if
    // uploaded segments completely cover its log tail. Older snapshots have longer tails, so if
    // the newest one's tail is not covered, neither is theirs.
    final Optional<SnapshotManifest> newestArchived =
        snapshotArchive.newestComplete(logId, eligible);
    if (newestArchived.isPresent()
        && snapshotCoversTail(newestArchived.get().index(), requiredIndex, segmentTail)) {
      return newestArchived.get();
    }

    // Fallback: check local PersistedSnapshotStore and upload the newest qualifying snapshot whose
    // tail is covered, even if the uploaded log covers it from index 1: a partition created by
    // scaling up starts from a bootstrap snapshot whose state the log does not hold. Concurrent
    // uploads of the same snapshot coalesce inside SnapshotArchive.
    final List<PersistedSnapshot> localSnapshots = localSnapshots();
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
        if (!eligible.test(manifest)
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

    // A local snapshot that cannot back this backup may still hold state the log never held, for
    // example a superseded bootstrap snapshot of a scaled up partition that was never archived.
    if (!localSnapshots.isEmpty()) {
      throw new SnapshotNotFoundException(
          "No archived or local snapshot of partition %d precedes checkpoint position %d with an uploaded log tail through index %d, but local snapshots %s exist"
              .formatted(
                  partitionId,
                  checkpointPosition,
                  requiredIndex,
                  localSnapshots.stream().map(PersistedSnapshot::getId).toList()));
    }

    // Without any snapshot, only a log uploaded continuously from index 1 makes the backup
    // restorable, which the caller verifies.
    return null;
  }

  /**
   * The snapshots of the local store, including a received bootstrap snapshot: the store reports it
   * as its latest snapshot, but not among its available snapshots.
   */
  private List<PersistedSnapshot> localSnapshots() {
    final Set<PersistedSnapshot> available =
        awaitActorFuture(snapshotStore.getAvailableSnapshots());
    final List<PersistedSnapshot> snapshots = new ArrayList<>(available);
    snapshotStore
        .getLatestSnapshot()
        .filter(
            latest ->
                available.stream().noneMatch(snapshot -> snapshot.getId().equals(latest.getId())))
        .ifPresent(snapshots::add);
    return snapshots;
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
      final long snapshotIndex, final long requiredIndex, final UploadedTail segmentTail) {
    final long tailStart = Math.max(1L, snapshotIndex + 1L);
    return tailStart > requiredIndex || segmentTail.coversFrom(tailStart);
  }

  private static ContiguityAndSegments resolveContiguityAndSegments(
      final UploadedTail segmentTail,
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
    segmentTail.extendUntilPosition(previousBackupPosition);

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
      final UploadedTail segmentTail, final long standaloneStartIndex) {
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
   * Whether an archived snapshot may back a backup of one history's checkpoint: it must precede the
   * checkpoint and be tagged with that history or, untagged, lie on its lineage as {@link
   * BackupLogView#selectSnapshot} requires. An untagged snapshot cannot prove which fork it was
   * taken on, so it could otherwise hold state from a branch the active history abandoned. The
   * lineage is resolved once per preparation, and only when an untagged snapshot is checked.
   */
  private final class EligibleSnapshots implements Predicate<SnapshotManifest> {

    private final LogId logId;
    private final UUID historyId;
    private final long checkpointPosition;
    private @Nullable Predicate<SnapshotManifest> onLineage;

    private EligibleSnapshots(
        final LogId logId, final UUID historyId, final long checkpointPosition) {
      this.logId = logId;
      this.historyId = historyId;
      this.checkpointPosition = checkpointPosition;
    }

    @Override
    public boolean test(final SnapshotManifest manifest) {
      if (!manifest.isBefore(checkpointPosition)) {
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
    private final List<UploadedSegment> segments = new ArrayList<>();
    private final Set<String> segmentKeys = new HashSet<>();
    private long coveredStart;
    private long uncoveredThrough;
    private long earliestCoveredPosition = Long.MAX_VALUE;

    private UploadedTail(final LogId logId, final UUID historyId, final long requiredIndex) {
      this.logId = logId;
      this.historyId = historyId;
      coveredStart = requiredIndex + 1L;
    }

    boolean coversFrom(final long start) {
      if (start >= coveredStart) {
        return true;
      }
      if (start <= uncoveredThrough) {
        return false;
      }
      final Optional<List<UploadedSegment>> covering =
          backupLogView.segmentsCovering(logId, historyId, start, coveredStart - 1L);
      if (covering.isEmpty()) {
        uncoveredThrough = start;
        return false;
      }
      covering.get().forEach(this::add);
      return true;
    }

    private void add(final UploadedSegment segment) {
      if (!segmentKeys.add(segment.key())) {
        return;
      }
      segments.add(segment);
      coveredStart = Math.min(coveredStart, segment.footer().indices().first());
      segment
          .footer()
          .positions()
          .ifPresent(
              positions ->
                  earliestCoveredPosition = Math.min(earliestCoveredPosition, positions.first()));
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
     * meets a gap, walking the uploaded log back with a single {@link
     * BackupLogView#segmentsCoveringBackTo} call.
     */
    void extendUntilPosition(final long position) {
      final long toIndex = coveredStart - 1L;
      if (toIndex < 1L || toIndex <= uncoveredThrough || earliestCoveredPosition <= position) {
        return;
      }
      final List<UploadedSegment> extension =
          backupLogView.segmentsCoveringBackTo(logId, historyId, toIndex, position);
      if (extension.isEmpty()) {
        uncoveredThrough = toIndex;
        return;
      }
      extension.forEach(this::add);
      if (coveredStart > 1L && earliestCoveredPosition > position) {
        // the walk stopped at a gap right before the extended suffix, and as a covered start,
        // coveredStart lies past every start known not to be covered
        uncoveredThrough = coveredStart - 1L;
      }
    }

    /** Earliest record position in the covered segments retained from {@code startIndex}. */
    OptionalLong earliestPositionCoveringFrom(final long startIndex) {
      coversFrom(startIndex);
      return earliestPosition(segment -> segment.footer().indices().last() >= startIndex);
    }

    List<String> segmentKeysCoveringFrom(final long startIndex) {
      coversFrom(startIndex);
      return segmentKeys(segment -> segment.footer().indices().last() >= startIndex);
    }

    /**
     * Keys of the covered segments holding a record at or after {@code position}, or entries from
     * {@code standaloneStartIndex} on. A segment whose last record is at {@code position} is kept,
     * as it may also hold later non-application entries, for example when it is a rollup that only
     * ends with them.
     */
    List<String> segmentKeysSincePositionOrIndex(
        final long position, final long standaloneStartIndex) {
      // The highest segment whose records all lie before position, and every segment ending at or
      // before it, only carry entries that precede the record at position.
      final long precedingUpToIndex =
          segments.stream()
              .filter(
                  segment ->
                      segment
                          .footer()
                          .positions()
                          .filter(positions -> positions.last() < position)
                          .isPresent())
              .mapToLong(segment -> segment.footer().indices().last())
              .max()
              .orElse(Long.MIN_VALUE);
      return segmentKeys(
          segment ->
              segment.footer().indices().last() >= standaloneStartIndex
                  || segment.footer().indices().last() > precedingUpToIndex);
    }

    private OptionalLong earliestPosition(final Predicate<UploadedSegment> included) {
      return segments.stream()
          .filter(included)
          .flatMap(segment -> segment.footer().positions().stream())
          .mapToLong(PositionRange::first)
          .min();
    }

    private List<String> segmentKeys(final Predicate<UploadedSegment> needed) {
      return segments.stream()
          .filter(needed)
          .sorted(Comparator.comparingLong(segment -> segment.footer().indices().last()))
          .map(UploadedSegment::key)
          .toList();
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
    private @Nullable FlushWaiter flushWaiter;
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
     * Starts waiting for the log flush unless a {@link #checkpointCommitted()} listener already
     * cancelled the preparation. Once cancelled, the preparation detaches from {@link LogFlushGate}
     * and completes {@link #workerExited()} only once a flush already serving it has settled.
     */
    private void flushLogUpTo(final long targetIndex) {
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        flushing = true;
      }

      final FlushWaiter waiter =
          logFlushGate.await(
              targetIndex,
              (uploadResult, flushErr) -> onLogFlushed(targetIndex, uploadResult, flushErr));

      // cancel() may have run before the waiter was published, when it could not detach it yet
      final boolean cancelledBeforePublished;
      synchronized (lock) {
        cancelledBeforePublished = cancelled && flushing;
        if (!cancelled && flushing) {
          flushWaiter = waiter;
        }
      }
      if (cancelledBeforePublished) {
        detachFromLogFlush(waiter);
      }
    }

    private void onLogFlushed(
        final long targetIndex,
        final LogUploader.@Nullable UploadResult uploadResult,
        final @Nullable Throwable flushErr) {
      final boolean wasCancelled;
      synchronized (lock) {
        flushing = false;
        flushWaiter = null;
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
      submitWorker(targetIndex, Objects.requireNonNull(uploadResult, "uploadResult"));
    }

    /**
     * Completes {@link #workerExited()} once the flush serving the detached waiter has settled, or
     * leaves that to {@link #onLogFlushed} if the gate is already notifying the waiter.
     */
    private void detachFromLogFlush(final FlushWaiter waiter) {
      final @Nullable CompletableFuture<Void> drained = logFlushGate.detach(waiter);
      if (drained != null) {
        drained.whenComplete((ignored, error) -> workerExited.complete(null));
      }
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
        return;
      }
      // cancel() may have run between publishing the task and queuing it, when removing it from
      // the queue was still a no-op
      final boolean cancelledBeforeQueued;
      synchronized (lock) {
        cancelledBeforeQueued = cancelled;
      }
      if (cancelledBeforeQueued
          && workerExecutor instanceof final BoundedVirtualThreadExecutor bounded) {
        bounded.remove(task);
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
      final @Nullable FlushWaiter toDetach;
      final boolean completeImmediately;
      synchronized (lock) {
        if (cancelled) {
          return;
        }
        cancelled = true;
        toCancelCommit = commitFuture;
        commitFuture = null;
        toCancelTask = workerTask;
        toDetach = flushWaiter;
        flushWaiter = null;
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
      if (toDetach != null) {
        detachFromLogFlush(toDetach);
      }
      if (toCancelTask != null) {
        toCancelTask.cancel(false);
        if (workerExecutor instanceof final BoundedVirtualThreadExecutor bounded) {
          // a cancelled task never runs; queued behind blocked workers it would only pile up
          bounded.remove(toCancelTask);
        }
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

  /**
   * Shares log flushes between preparations, so that at most one {@link LogFlusher#uploadUpTo} call
   * is in flight and a cancelled preparation never leaves a flush request behind.
   *
   * <p>A waiter is served by the in-flight flush if its target index is at most the flush's, and
   * otherwise by a single follow-up flush through the highest target of the remaining waiters,
   * started once the in-flight flush settled. Detaching a cancelled waiter removes it right away,
   * so even if the flusher is blocked, cancelled preparations neither queue flush requests nor stay
   * referenced by the gate.
   */
  private static final class LogFlushGate {

    private final LogFlusher logFlusher;
    private final Object lock = new Object();
    private final Set<FlushWaiter> waiters = new HashSet<>();
    private @Nullable FlushRun inFlight;

    private LogFlushGate(final LogFlusher logFlusher) {
      this.logFlusher = logFlusher;
    }

    /**
     * Registers a waiter notified once the log is flushed through {@code targetIndex}, possibly
     * before this method returns.
     */
    FlushWaiter await(final long targetIndex, final FlushCallback onFlushed) {
      final var waiter = new FlushWaiter(targetIndex, onFlushed);
      final @Nullable FlushRun toStart;
      synchronized (lock) {
        waiters.add(waiter);
        toStart = inFlight == null ? startRun(targetIndex) : null;
      }
      if (toStart != null) {
        launch(toStart);
      }
      return waiter;
    }

    /**
     * Removes {@code waiter}, returning a future that completes once the flush serving it, if any,
     * has settled, or {@code null} if the waiter is already being notified.
     */
    @Nullable CompletableFuture<Void> detach(final FlushWaiter waiter) {
      synchronized (lock) {
        if (!waiters.remove(waiter)) {
          return null;
        }
        if (inFlight != null && waiter.targetIndex() <= inFlight.targetIndex()) {
          return inFlight.settled();
        }
        return CompletableFuture.completedFuture(null);
      }
    }

    private FlushRun startRun(final long targetIndex) {
      final var run = new FlushRun(targetIndex, new CompletableFuture<>());
      inFlight = run;
      return run;
    }

    private void launch(final FlushRun run) {
      final ActorFuture<LogUploader.UploadResult> flushFuture;
      try {
        flushFuture =
            Objects.requireNonNull(
                logFlusher.uploadUpTo(run.targetIndex()), "logFlusher returned null future");
      } catch (final Throwable t) {
        onRunSettled(run, null, t);
        return;
      }
      // Not the calling actor: if it closes before the flush completes, an actor-bound callback
      // would be discarded and the waiters would never be notified.
      flushFuture.onComplete((result, error) -> onRunSettled(run, result, error), Runnable::run);
    }

    private void onRunSettled(
        final FlushRun run,
        final LogUploader.@Nullable UploadResult result,
        final @Nullable Throwable error) {
      final List<FlushWaiter> served = new ArrayList<>();
      final @Nullable FlushRun followUp;
      synchronized (lock) {
        final var remaining = waiters.iterator();
        while (remaining.hasNext()) {
          final FlushWaiter waiter = remaining.next();
          if (waiter.targetIndex() <= run.targetIndex()) {
            remaining.remove();
            served.add(waiter);
          }
        }
        inFlight = null;
        followUp =
            waiters.isEmpty()
                ? null
                : startRun(waiters.stream().mapToLong(FlushWaiter::targetIndex).max().getAsLong());
      }
      run.settled().complete(null);
      served.forEach(waiter -> notify(waiter, result, error));
      if (followUp != null) {
        launch(followUp);
      }
    }

    private static void notify(
        final FlushWaiter waiter,
        final LogUploader.@Nullable UploadResult result,
        final @Nullable Throwable error) {
      try {
        waiter.onFlushed().accept(result, error);
      } catch (final RuntimeException e) {
        LOG.warn("Failed to notify a streaming backup preparation of a log flush", e);
      }
    }
  }

  /** One {@link LogFlusher#uploadUpTo} call, whose {@code settled} future completes once. */
  private record FlushRun(long targetIndex, CompletableFuture<Void> settled) {}

  /** A preparation waiting for the log to be flushed through {@code targetIndex}. */
  private static final class FlushWaiter {

    private final long targetIndex;
    private final FlushCallback onFlushed;

    private FlushWaiter(final long targetIndex, final FlushCallback onFlushed) {
      this.targetIndex = targetIndex;
      this.onFlushed = onFlushed;
    }

    long targetIndex() {
      return targetIndex;
    }

    FlushCallback onFlushed() {
      return onFlushed;
    }
  }

  @FunctionalInterface
  private interface FlushCallback {
    void accept(LogUploader.@Nullable UploadResult result, @Nullable Throwable error);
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

  /** Collects asynchronous snapshot reservation releases a preparation awaits before exiting. */
  @FunctionalInterface
  private interface ReleaseTracker {
    void track(CompletableFuture<Void> release);
  }
}
