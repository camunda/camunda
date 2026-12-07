/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.SnapshotArchive.UploadResult;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Leader-side background snapshot uploader listening for newly persisted local snapshots and
 * streaming them into {@link SnapshotArchive} on a bounded backup worker {@link Executor}.
 *
 * <p>Guarantees:
 *
 * <ul>
 *   <li><strong>Single-flight, latest-wins:</strong> at most one upload runs per partition at a
 *       time. If a newer snapshot persists while an older upload is still in flight, any previously
 *       queued candidate is superseded and its reservation released immediately.
 *   <li><strong>Reservation safety:</strong> each candidate snapshot is reserved before offloading
 *       and released in a {@code finally} block once the upload completes or is cancelled.
 *   <li><strong>Clean teardown:</strong> {@link #closeAsync()} stops accepting new snapshots,
 *       releases any queued reservation, interrupts an in-flight upload, and returns a future that
 *       completes only after the worker has exited and released its active reservation.
 * </ul>
 */
public final class SnapshotUploader implements PersistedSnapshotListener {

  private static final Logger LOG = LoggerFactory.getLogger(SnapshotUploader.class);

  private final int partitionId;
  private final SnapshotArchive archive;
  private final HistorySupplier historySupplier;
  private final BackupFormatGate formatGate;
  private final SnapshotUploadPolicy policy;
  private final Executor executor;
  private final InstantSource clock;
  private final SnapshotUploadMetrics metrics;

  private final Object lock = new Object();
  private boolean closed;
  private boolean running;
  private @Nullable PendingUpload pending;
  private @Nullable Thread workerThread;
  private @Nullable CompletableFuture<Void> activeRun;
  private @Nullable Instant lastUploadedAt;
  private @Nullable SnapshotManifest latestUploaded;

  public SnapshotUploader(
      final int partitionId,
      final SnapshotArchive archive,
      final HistorySupplier historySupplier,
      final BackupFormatGate formatGate,
      final SnapshotUploadPolicy policy,
      final Executor executor,
      final InstantSource clock,
      final SnapshotUploadMetrics metrics) {
    this.partitionId = partitionId;
    this.archive = Objects.requireNonNull(archive, "archive");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.formatGate = Objects.requireNonNull(formatGate, "formatGate");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
  }

  @Override
  public void onNewSnapshot(final PersistedSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    if (!formatGate.useNewLayout()) {
      return;
    }

    final Optional<Instant> previousUpload;
    synchronized (lock) {
      if (closed) {
        return;
      }
      previousUpload = Optional.ofNullable(lastUploadedAt);
    }

    if (!policy.shouldUploadSnapshot(snapshot, previousUpload, clock.instant())) {
      LOG.debug(
          "Skipping background upload for snapshot {} on partition {} per upload policy",
          snapshot.getId(),
          partitionId);
      return;
    }

    snapshot
        .reserve()
        .onComplete(
            (reservation, error) -> {
              if (error != null) {
                LOG.debug(
                    "Could not reserve snapshot {} on partition {} for background upload",
                    snapshot.getId(),
                    partitionId,
                    error);
                return;
              }
              enqueue(snapshot, reservation);
            });
  }

  /**
   * Records a snapshot that was uploaded outside the background listener (for example, by an
   * on-demand fallback during backup creation) so upload policy and staleness metrics stay
   * accurate.
   */
  public void recordUploadedExternally(final UploadResult result, final Duration duration) {
    Objects.requireNonNull(result, "result");
    Objects.requireNonNull(duration, "duration");
    synchronized (lock) {
      updateLatestLocked(result.manifest());
    }
    metrics.recordUploaded(
        result.manifest().uploadedAt(), result.uploadedBytes(), result.alreadyPresent(), duration);
  }

  /** Returns the newest snapshot manifest uploaded or observed by this uploader, if any. */
  public Optional<SnapshotManifest> latestUploaded() {
    synchronized (lock) {
      return Optional.ofNullable(latestUploaded);
    }
  }

  /** Returns the timestamp of the last successful snapshot upload, if any. */
  public Optional<Instant> lastUploadedAt() {
    synchronized (lock) {
      return Optional.ofNullable(lastUploadedAt);
    }
  }

  /**
   * Stops accepting new snapshots, releases any queued candidate, interrupts an active upload, and
   * completes once the worker thread has exited and released its active reservation.
   */
  public CompletableFuture<Void> closeAsync() {
    final PendingUpload toRelease;
    final CompletableFuture<Void> completion;
    final Thread activeThread;
    synchronized (lock) {
      closed = true;
      toRelease = pending;
      pending = null;
      activeThread = workerThread;
      completion = activeRun != null ? activeRun : CompletableFuture.completedFuture(null);
    }
    if (toRelease != null) {
      releaseQuietly(toRelease);
    }
    if (activeThread != null) {
      activeThread.interrupt();
    }
    return completion;
  }

  private void enqueue(final PersistedSnapshot snapshot, final SnapshotReservation reservation) {
    final PendingUpload superseded;
    final CompletableFuture<Void> runFuture;

    synchronized (lock) {
      if (closed) {
        releaseQuietly(snapshot, reservation);
        return;
      }
      if (pending != null && isOlderThan(snapshot, pending.snapshot())) {
        releaseQuietly(snapshot, reservation);
        return;
      }
      superseded = pending;
      pending = new PendingUpload(snapshot, reservation);
      if (!running) {
        running = true;
        runFuture = new CompletableFuture<>();
        activeRun = runFuture;
      } else {
        runFuture = null;
      }
    }

    if (superseded != null) {
      releaseQuietly(superseded);
    }

    if (runFuture != null) {
      try {
        executor.execute(() -> drain(runFuture));
      } catch (final RejectedExecutionException e) {
        final PendingUpload dropped;
        synchronized (lock) {
          dropped = pending;
          pending = null;
          if (activeRun == runFuture) {
            running = false;
            activeRun = null;
          }
        }
        if (dropped != null) {
          releaseQuietly(dropped);
        }
        runFuture.complete(null);
        LOG.debug(
            "Background snapshot upload for partition {} rejected during shutdown", partitionId, e);
      }
    }
  }

  private void drain(final CompletableFuture<Void> runFuture) {
    try {
      while (true) {
        final PendingUpload next;
        final PendingUpload droppedOnClose;
        synchronized (lock) {
          if (closed) {
            droppedOnClose = pending;
            pending = null;
            next = null;
          } else if (pending == null) {
            running = false;
            workerThread = null;
            if (activeRun == runFuture) {
              activeRun = null;
            }
            return;
          } else {
            next = pending;
            pending = null;
            workerThread = Thread.currentThread();
            droppedOnClose = null;
          }
        }

        if (next == null) {
          if (droppedOnClose != null) {
            releaseQuietly(droppedOnClose);
          }
          return;
        }

        try {
          uploadOne(next.snapshot());
        } finally {
          synchronized (lock) {
            workerThread = null;
          }
          // Clear any interrupt flag set by closeAsync() before returning thread to shared pool
          Thread.interrupted();
          releaseQuietly(next);
        }
      }
    } finally {
      synchronized (lock) {
        if (activeRun == runFuture) {
          running = false;
          workerThread = null;
          activeRun = null;
        }
      }
      runFuture.complete(null);
    }
  }

  private void uploadOne(final PersistedSnapshot snapshot) {
    final Optional<HistoryInfo> historyOpt = historySupplier.current();
    if (historyOpt.isEmpty()) {
      LOG.debug(
          "Deferring snapshot {} upload on partition {}: cluster history not yet available",
          snapshot.getId(),
          partitionId);
      return;
    }

    final HistoryInfo history = historyOpt.get();
    final LogId logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
    final long startNanos = System.nanoTime();
    try {
      final UploadResult result =
          archive.uploadIfAbsent(logId, snapshot, Optional.of(history.historyId()));
      final Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
      synchronized (lock) {
        updateLatestLocked(result.manifest());
      }
      metrics.recordUploaded(
          result.manifest().uploadedAt(), result.uploadedBytes(), result.alreadyPresent(), elapsed);
      LOG.debug(
          "Archived snapshot {} for partition {} (alreadyPresent={}, bytes={})",
          snapshot.getId(),
          partitionId,
          result.alreadyPresent(),
          result.uploadedBytes());
    } catch (final Exception e) {
      if (isClosed()) {
        LOG.debug(
            "Background snapshot upload of {} on partition {} aborted on close",
            snapshot.getId(),
            partitionId,
            e);
        return;
      }
      metrics.recordError();
      LOG.warn(
          "Failed to upload snapshot {} to archive for partition {}",
          snapshot.getId(),
          partitionId,
          e);
    }
  }

  private static boolean isOlderThan(
      final PersistedSnapshot candidate, final PersistedSnapshot incumbent) {
    if (candidate.getIndex() != incumbent.getIndex()) {
      return candidate.getIndex() < incumbent.getIndex();
    }
    return candidate.getTerm() < incumbent.getTerm();
  }

  private void updateLatestLocked(final SnapshotManifest manifest) {
    if (latestUploaded == null || manifest.index() >= latestUploaded.index()) {
      latestUploaded = manifest;
    }
    if (lastUploadedAt == null || manifest.uploadedAt().isAfter(lastUploadedAt)) {
      lastUploadedAt = manifest.uploadedAt();
    }
  }

  private boolean isClosed() {
    synchronized (lock) {
      return closed;
    }
  }

  private static void releaseQuietly(final PendingUpload pendingUpload) {
    releaseQuietly(pendingUpload.snapshot(), pendingUpload.reservation());
  }

  private static void releaseQuietly(
      final PersistedSnapshot snapshot, final SnapshotReservation reservation) {
    try {
      reservation.release();
    } catch (final Exception e) {
      LOG.debug("Failed to release reservation for snapshot {}", snapshot.getId(), e);
    }
  }

  private record PendingUpload(PersistedSnapshot snapshot, SnapshotReservation reservation) {}
}
