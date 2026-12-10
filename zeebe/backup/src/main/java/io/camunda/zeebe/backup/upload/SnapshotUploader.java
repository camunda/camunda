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
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Leader-side background snapshot uploader listening for newly persisted local snapshots and
 * streaming them into {@link SnapshotArchive} on a caller-supplied blocking-I/O {@link Executor}
 * (for example one virtual thread per task).
 *
 * <p>Guarantees:
 *
 * <ul>
 *   <li><strong>Single-flight, latest-wins:</strong> at most one upload runs per partition at a
 *       time. Candidate ordering uses {@link SnapshotId#compareTo(SnapshotId)} with a term
 *       tie-breaker; snapshots with equal progress (for example forced snapshots that differ only
 *       in their checksum suffix) are ordered by notification. The newest accepted candidate is
 *       retained beyond the pending slot so delayed reservations for older snapshots are rejected
 *       even after a newer upload starts.
 *   <li><strong>Retry with backoff:</strong> if an upload fails or cluster history is not yet
 *       available, the newest candidate reservation is retained and retried with exponential
 *       backoff off the worker thread until it succeeds, is superseded by a newer snapshot, or the
 *       uploader closes. A prolonged store outage warns once rather than on every retry.
 *   <li><strong>Stop on unsupported store:</strong> if the archive's object store does not exist
 *       for this backup store ({@link UnsupportedOperationException}), uploads stop for good after
 *       one warning instead of retrying as an outage; candidates are released and later snapshots
 *       are ignored.
 *   <li><strong>Clean teardown:</strong> {@link #closeAsync()} stops accepting new snapshots,
 *       cancels scheduled retries, drops a drain the executor accepted but has not started yet,
 *       interrupts an active upload under lock, and completes only after every in-flight
 *       reservation callback, active upload, and async reservation release has settled.
 * </ul>
 */
public final class SnapshotUploader implements PersistedSnapshotListener {

  static final Duration DEFAULT_INITIAL_RETRY_DELAY = Duration.ofSeconds(1);
  static final Duration DEFAULT_MAX_RETRY_DELAY = OutageBackoff.DEFAULT_MAX_BACKOFF;

  private static final Logger LOG = LoggerFactory.getLogger(SnapshotUploader.class);

  private final int partitionId;
  private final SnapshotArchive archive;
  private final HistorySupplier historySupplier;
  private final BackupFormatGate formatGate;
  private final SnapshotUploadPolicy policy;
  private final Executor executor;
  private final InstantSource clock;
  private final SnapshotUploadMetrics metrics;
  private final AutoCloseable onClose;
  private final RetryScheduler retryScheduler;
  private final OutageBackoff backoff;
  private final AtomicBoolean onCloseInvoked = new AtomicBoolean(false);

  private final Object lock = new Object();
  private boolean closed;
  private boolean objectStoreUnsupported;
  private boolean running;
  private int inFlightReservations;
  private int inFlightReleases;
  private int consecutiveUploadErrors;
  private long retryGeneration;
  private long notificationSequence;
  private @Nullable PendingUpload pending;
  private @Nullable Candidate newestAccepted;
  private @Nullable Runnable scheduledRetryCancel;
  private @Nullable QueuedDrain queuedDrain;
  private @Nullable Thread workerThread;
  private @Nullable CompletableFuture<Void> closeFuture;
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
    this(
        partitionId,
        archive,
        historySupplier,
        formatGate,
        policy,
        executor,
        clock,
        metrics,
        () -> {});
  }

  public SnapshotUploader(
      final int partitionId,
      final SnapshotArchive archive,
      final HistorySupplier historySupplier,
      final BackupFormatGate formatGate,
      final SnapshotUploadPolicy policy,
      final Executor executor,
      final InstantSource clock,
      final SnapshotUploadMetrics metrics,
      final AutoCloseable onClose) {
    this(
        partitionId,
        archive,
        historySupplier,
        formatGate,
        policy,
        executor,
        clock,
        metrics,
        onClose,
        defaultRetryScheduler(),
        DEFAULT_INITIAL_RETRY_DELAY,
        DEFAULT_MAX_RETRY_DELAY);
  }

  public SnapshotUploader(
      final int partitionId,
      final SnapshotArchive archive,
      final HistorySupplier historySupplier,
      final BackupFormatGate formatGate,
      final SnapshotUploadPolicy policy,
      final Executor executor,
      final InstantSource clock,
      final SnapshotUploadMetrics metrics,
      final AutoCloseable onClose,
      final RetryScheduler retryScheduler,
      final Duration initialRetryDelay,
      final Duration maxRetryDelay) {
    this.partitionId = partitionId;
    this.archive = Objects.requireNonNull(archive, "archive");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.formatGate = Objects.requireNonNull(formatGate, "formatGate");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.onClose = Objects.requireNonNull(onClose, "onClose");
    this.retryScheduler = Objects.requireNonNull(retryScheduler, "retryScheduler");
    backoff = new OutageBackoff(initialRetryDelay, maxRetryDelay);
  }

  @Override
  public void onNewSnapshot(final PersistedSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    if (!formatGate.useNewLayout()) {
      return;
    }

    final Candidate candidate;
    final Optional<Instant> previousUpload;
    synchronized (lock) {
      if (closed || objectStoreUnsupported) {
        return;
      }
      candidate = new Candidate(snapshot.snapshotId(), ++notificationSequence);
      if (!candidate.isNewerThan(newestAccepted)) {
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

    synchronized (lock) {
      if (closed) {
        return;
      }
      inFlightReservations++;
    }
    // Start staleness tracking on admission: the reservation or the queued drain may never run.
    metrics.recordAttemptStarted();

    final ActorFuture<SnapshotReservation> reserveFuture;
    try {
      reserveFuture = snapshot.reserve();
    } catch (final RuntimeException e) {
      LOG.debug(
          "Could not reserve snapshot {} on partition {} for background upload",
          snapshot.getId(),
          partitionId,
          e);
      finishReservationWithoutEnqueue();
      return;
    }

    // Explicit executor: if the snapshot store's actor closes after granting the reservation, an
    // actor-scheduled callback could be discarded and closeAsync() would wait forever.
    reserveFuture.onComplete(
        (reservation, error) -> {
          if (error != null || reservation == null) {
            LOG.debug(
                "Could not reserve snapshot {} on partition {} for background upload",
                snapshot.getId(),
                partitionId,
                error);
            finishReservationWithoutEnqueue();
            return;
          }
          enqueueAfterReservation(candidate, snapshot, reservation);
        },
        Runnable::run);
  }

  /**
   * Records a snapshot that was uploaded outside the background listener (for example, by an
   * on-demand fallback during backup creation) so upload policy and staleness metrics stay
   * accurate.
   */
  public void recordUploadedExternally(final UploadResult result, final Duration duration) {
    Objects.requireNonNull(result, "result");
    Objects.requireNonNull(duration, "duration");
    final boolean newest;
    synchronized (lock) {
      newest = updateLatestLocked(result.manifest());
    }
    recordUploadMetrics(result, duration, newest);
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
   * Stops accepting new snapshots, cancels scheduled retries, releases any queued candidate,
   * interrupts an active upload, and completes once all in-flight reservation callbacks, worker
   * uploads, and reservation releases have finished.
   */
  public CompletableFuture<Void> closeAsync() {
    final PendingUpload toRelease;
    final Runnable retryToCancel;
    final CompletableFuture<Void> completion;
    final boolean alreadyIdle;
    synchronized (lock) {
      closed = true;
      retryGeneration++;
      retryToCancel = scheduledRetryCancel;
      scheduledRetryCancel = null;
      toRelease = pending;
      pending = null;
      if (toRelease != null) {
        inFlightReleases++;
      }
      if (queuedDrain != null) {
        // The executor may never run an accepted task (e.g. shutdownNow()); pending is already
        // cleared, so the queued drain has nothing left to do and must not keep close waiting.
        queuedDrain = null;
        running = false;
      }
      if (workerThread != null) {
        // Interrupt while holding lock so the worker cannot have moved on to an unrelated task.
        workerThread.interrupt();
      }
      if (closeFuture == null) {
        closeFuture = new CompletableFuture<>();
      }
      completion = closeFuture;
      alreadyIdle = isIdleLocked();
    }
    if (retryToCancel != null) {
      retryToCancel.run();
    }
    if (toRelease != null) {
      executeRelease(toRelease);
    }
    if (alreadyIdle) {
      completeClose(completion);
    }
    return completion;
  }

  private void finishReservationWithoutEnqueue() {
    final CompletableFuture<Void> toComplete;
    synchronized (lock) {
      inFlightReservations--;
      toComplete = closed && isIdleLocked() ? closeFuture : null;
    }
    if (toComplete != null) {
      completeClose(toComplete);
    }
  }

  private void enqueueAfterReservation(
      final Candidate candidate,
      final PersistedSnapshot snapshot,
      final SnapshotReservation reservation) {
    final PendingUpload toRelease;
    final Runnable retryToCancel;
    final QueuedDrain drainToSubmit;

    synchronized (lock) {
      inFlightReservations--;
      if (closed || objectStoreUnsupported || !candidate.isNewerThan(newestAccepted)) {
        toRelease = new PendingUpload(snapshot, reservation);
        inFlightReleases++;
        retryToCancel = null;
        drainToSubmit = null;
      } else {
        newestAccepted = candidate;
        toRelease = pending;
        if (toRelease != null) {
          inFlightReleases++;
        }
        pending = new PendingUpload(snapshot, reservation);
        retryGeneration++;
        retryToCancel = scheduledRetryCancel;
        scheduledRetryCancel = null;
        drainToSubmit = running ? null : queueDrainLocked();
      }
    }

    if (retryToCancel != null) {
      retryToCancel.run();
    }
    if (toRelease != null) {
      executeRelease(toRelease);
    }
    if (drainToSubmit != null) {
      submitDrain(drainToSubmit);
    }
  }

  private QueuedDrain queueDrainLocked() {
    running = true;
    final var drain = new QueuedDrain();
    queuedDrain = drain;
    return drain;
  }

  private void submitDrain(final QueuedDrain drain) {
    try {
      executor.execute(drain);
    } catch (final RejectedExecutionException e) {
      LOG.debug(
          "Background snapshot upload for partition {} rejected during shutdown", partitionId, e);
      onDrainDiscarded(drain);
    }
  }

  private void onDrainDiscarded(final QueuedDrain drain) {
    final PendingUpload dropped;
    final Runnable retryToCancel;
    final CompletableFuture<Void> toComplete;
    synchronized (lock) {
      if (queuedDrain != drain) {
        // closeAsync() already dropped this drain and released its pending candidate
        return;
      }
      queuedDrain = null;
      dropped = pending;
      pending = null;
      if (dropped != null) {
        inFlightReleases++;
      }
      retryGeneration++;
      retryToCancel = scheduledRetryCancel;
      scheduledRetryCancel = null;
      running = false;
      workerThread = null;
      toComplete = closed && isIdleLocked() ? closeFuture : null;
    }
    if (retryToCancel != null) {
      retryToCancel.run();
    }
    if (dropped != null) {
      executeRelease(dropped);
    }
    if (toComplete != null) {
      completeClose(toComplete);
    }
  }

  private void drain(final QueuedDrain drain) {
    synchronized (lock) {
      if (queuedDrain != drain) {
        // closeAsync() dropped this drain before the executor started it
        return;
      }
      queuedDrain = null;
    }
    while (true) {
      final PendingUpload next;
      final CompletableFuture<Void> toComplete;
      synchronized (lock) {
        // closeAsync() clears pending and closed uploaders never accept candidates, so a closed
        // uploader always has nothing left to drain here.
        if (closed || pending == null) {
          running = false;
          workerThread = null;
          toComplete = closed && isIdleLocked() ? closeFuture : null;
          next = null;
        } else {
          next = pending;
          pending = null;
          workerThread = Thread.currentThread();
          toComplete = null;
        }
      }

      if (next == null) {
        if (toComplete != null) {
          completeClose(toComplete);
        }
        return;
      }

      final UploadOutcome outcome;
      try {
        outcome = uploadOne(next.snapshot());
      } catch (final Throwable t) {
        synchronized (lock) {
          workerThread = null;
          running = false;
          // finishRelease() owns close completion once this release settles.
          inFlightReleases++;
        }
        Thread.interrupted();
        executeRelease(next);
        throw t;
      } finally {
        synchronized (lock) {
          workerThread = null;
        }
        // Clear any interrupt flag set by closeAsync() before the executor reuses this thread
        Thread.interrupted();
      }

      final PendingUpload toRelease;
      final @Nullable PendingUpload droppedPending;
      final Duration retryDelay;
      final long scheduledGen;
      synchronized (lock) {
        droppedPending = outcome == UploadOutcome.UNSUPPORTED ? pending : null;
        if (droppedPending != null) {
          pending = null;
          inFlightReleases++;
        }
        if (outcome == UploadOutcome.UPLOADED) {
          backoff.onSuccess();
          toRelease = next;
          inFlightReleases++;
          retryDelay = null;
          scheduledGen = 0L;
        } else if (outcome == UploadOutcome.UNSUPPORTED || closed || pending != null) {
          // The store cannot archive snapshots, the uploader is closing, or a newer snapshot
          // already superseded this candidate.
          toRelease = next;
          inFlightReleases++;
          retryDelay = null;
          scheduledGen = 0L;
        } else {
          // Retain the newest candidate and retry with exponential backoff off the worker thread.
          pending = next;
          retryDelay = backoff.onFailure().retryDelay();
          scheduledGen = ++retryGeneration;
          running = false;
          toRelease = null;
        }
      }

      if (toRelease != null) {
        executeRelease(toRelease);
      }
      if (droppedPending != null) {
        executeRelease(droppedPending);
      }
      if (retryDelay != null) {
        scheduleRetry(retryDelay, scheduledGen);
        return;
      }
    }
  }

  private void scheduleRetry(final Duration delay, final long expectedGen) {
    final Runnable cancelHandle;
    try {
      cancelHandle = retryScheduler.schedule(delay, () -> onRetryTimer(expectedGen));
    } catch (final RuntimeException e) {
      LOG.debug("Failed to schedule snapshot upload retry on partition {}", partitionId, e);
      onRetrySchedulingFailed(expectedGen);
      return;
    }

    boolean cancelImmediately = false;
    synchronized (lock) {
      if (closed || retryGeneration != expectedGen) {
        cancelImmediately = true;
      } else {
        scheduledRetryCancel = cancelHandle;
      }
    }
    if (cancelImmediately && cancelHandle != null) {
      cancelHandle.run();
    }
  }

  /**
   * Releases the candidate whose retry could not be scheduled, unless a newer snapshot or close
   * already advanced the generation and took over the pending slot and drain state.
   */
  private void onRetrySchedulingFailed(final long expectedGen) {
    final PendingUpload dropped;
    synchronized (lock) {
      if (retryGeneration != expectedGen) {
        return;
      }
      dropped = pending;
      pending = null;
      if (dropped != null) {
        inFlightReleases++;
      }
    }
    if (dropped != null) {
      executeRelease(dropped);
    }
  }

  private void onRetryTimer(final long expectedGen) {
    final QueuedDrain drainToSubmit;
    synchronized (lock) {
      if (closed || retryGeneration != expectedGen || pending == null || running) {
        return;
      }
      scheduledRetryCancel = null;
      drainToSubmit = queueDrainLocked();
    }
    submitDrain(drainToSubmit);
  }

  private UploadOutcome uploadOne(final PersistedSnapshot snapshot) {
    final long startNanos = System.nanoTime();
    try {
      final Optional<HistoryInfo> historyOpt = historySupplier.current();
      if (historyOpt.isEmpty()) {
        LOG.debug(
            "Deferring snapshot {} upload on partition {}: cluster history not yet available",
            snapshot.getId(),
            partitionId);
        return UploadOutcome.DEFERRED;
      }

      final HistoryInfo history = historyOpt.get();
      final LogId logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
      final UploadResult result =
          archive.uploadIfAbsent(logId, snapshot, Optional.of(history.historyId()));
      final Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
      final int previousUploadErrors;
      final boolean newest;
      synchronized (lock) {
        newest = updateLatestLocked(result.manifest());
        previousUploadErrors = consecutiveUploadErrors;
        consecutiveUploadErrors = 0;
      }
      if (previousUploadErrors > 0) {
        LOG.info(
            "Background snapshot uploads on partition {} recovered after {} failed attempt(s)",
            partitionId,
            previousUploadErrors);
      }
      recordUploadMetrics(result, elapsed, newest);
      LOG.debug(
          "Archived snapshot {} for partition {} (alreadyPresent={}, bytes={})",
          snapshot.getId(),
          partitionId,
          result.alreadyPresent(),
          result.uploadedBytes());
      return UploadOutcome.UPLOADED;
    } catch (final UnsupportedOperationException e) {
      if (isClosed()) {
        LOG.debug(
            "Background snapshot upload of {} on partition {} aborted on close",
            snapshot.getId(),
            partitionId,
            e);
        return UploadOutcome.FAILED;
      }
      stopOnUnsupportedObjectStore(snapshot, e);
      return UploadOutcome.UNSUPPORTED;
    } catch (final Exception e) {
      if (isClosed()) {
        LOG.debug(
            "Background snapshot upload of {} on partition {} aborted on close",
            snapshot.getId(),
            partitionId,
            e);
        return UploadOutcome.FAILED;
      }
      metrics.recordError();
      logUploadError(snapshot, e);
      return UploadOutcome.FAILED;
    }
  }

  /**
   * Warns once per outage, i.e. on the first failed upload after a success or since the start, and
   * logs every retry failing in the same outage at debug level. History deferrals are not upload
   * errors and neither start nor end an outage.
   */
  private void logUploadError(final PersistedSnapshot snapshot, final Exception error) {
    final int uploadErrors;
    synchronized (lock) {
      uploadErrors = ++consecutiveUploadErrors;
    }
    if (uploadErrors == 1) {
      LOG.warn(
          "Failed to upload snapshot {} to archive for partition {}; retrying, and logging further"
              + " failures at debug level until an upload succeeds",
          snapshot.getId(),
          partitionId,
          error);
    } else {
      LOG.debug(
          "Failed to upload snapshot {} to archive for partition {} ({} consecutive failures)",
          snapshot.getId(),
          partitionId,
          uploadErrors,
          error);
    }
  }

  private void stopOnUnsupportedObjectStore(
      final PersistedSnapshot snapshot, final UnsupportedOperationException cause) {
    final boolean firstTime;
    synchronized (lock) {
      firstTime = !objectStoreUnsupported;
      objectStoreUnsupported = true;
    }
    if (firstTime) {
      LOG.warn(
          "Stopping background snapshot uploads on partition {}: the backup store does not support"
              + " archiving snapshot {}",
          partitionId,
          snapshot.getId(),
          cause);
    }
  }

  private void executeRelease(final PendingUpload pendingUpload) {
    final ActorFuture<Void> releaseFuture;
    try {
      releaseFuture = pendingUpload.reservation().release();
    } catch (final Exception e) {
      LOG.debug(
          "Failed to release reservation for snapshot {}", pendingUpload.snapshot().getId(), e);
      finishRelease();
      return;
    }
    if (releaseFuture == null) {
      finishRelease();
      return;
    }
    // Explicit executor: callers include backup worker threads, which are not actors.
    releaseFuture.onComplete(
        (ignored, error) -> {
          if (error != null) {
            LOG.debug(
                "Failed to release reservation for snapshot {}",
                pendingUpload.snapshot().getId(),
                error);
          }
          finishRelease();
        },
        Runnable::run);
  }

  private void finishRelease() {
    final CompletableFuture<Void> toComplete;
    synchronized (lock) {
      inFlightReleases--;
      toComplete = closed && isIdleLocked() ? closeFuture : null;
    }
    if (toComplete != null) {
      completeClose(toComplete);
    }
  }

  private boolean isIdleLocked() {
    return !running && inFlightReservations == 0 && inFlightReleases == 0;
  }

  /**
   * Runs {@code onClose} exactly once and completes the shared close future only afterwards. Losing
   * callers return without completing, so no {@link #closeAsync()} caller observes completion while
   * {@code onClose} is still running.
   */
  private void completeClose(final CompletableFuture<Void> completion) {
    if (!onCloseInvoked.compareAndSet(false, true)) {
      return;
    }
    try {
      onClose.close();
    } catch (final Exception e) {
      LOG.debug("Failed to close snapshot uploader resources on partition {}", partitionId, e);
    }
    completion.complete(null);
  }

  /** Returns whether {@code manifest} became the newest uploaded manifest. */
  private boolean updateLatestLocked(final SnapshotManifest manifest) {
    if (lastUploadedAt == null || manifest.uploadedAt().isAfter(lastUploadedAt)) {
      lastUploadedAt = manifest.uploadedAt();
    }
    if (latestUploaded == null || SnapshotArchive.compareManifests(manifest, latestUploaded) >= 0) {
      latestUploaded = manifest;
      return true;
    }
    return false;
  }

  /**
   * Counts every transfer, but moves the age reference only for the newest manifest: a late upload
   * of an older snapshot does not make the newest archived snapshot any fresher.
   */
  private void recordUploadMetrics(
      final UploadResult result, final Duration duration, final boolean newest) {
    metrics.recordUploaded(result.uploadedBytes(), result.alreadyPresent(), duration);
    if (newest) {
      metrics.recordNewestUploadedAt(result.manifest().uploadedAt());
    }
  }

  private boolean isClosed() {
    synchronized (lock) {
      return closed;
    }
  }

  private static RetryScheduler defaultRetryScheduler() {
    return (delay, task) -> {
      final var cancelled = new AtomicBoolean(false);
      final long delayMs = Math.max(1L, delay.toMillis());
      CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS)
          .execute(
              () -> {
                if (!cancelled.get()) {
                  task.run();
                }
              });
      return () -> cancelled.set(true);
    };
  }

  /** Schedules a one-shot retry after {@code delay} and returns a cancel handle. */
  @FunctionalInterface
  public interface RetryScheduler {
    Runnable schedule(Duration delay, Runnable task);
  }

  private enum UploadOutcome {
    UPLOADED,
    DEFERRED,
    FAILED,
    UNSUPPORTED
  }

  private record PendingUpload(PersistedSnapshot snapshot, SnapshotReservation reservation) {}

  /**
   * One submission of {@link #drain} to the executor. Its identity tells whether the executor
   * started it before {@link #closeAsync()} dropped it, so a task that the executor accepted but
   * never runs cannot keep close waiting, and a late start of a dropped task does nothing.
   */
  private final class QueuedDrain implements Runnable {
    @Override
    public void run() {
      drain(this);
    }
  }

  /**
   * A snapshot notification. Snapshots are ordered by progress and term; equal-progress snapshots
   * differ only in their checksum suffix, which is not chronological, so notification order
   * decides.
   */
  private record Candidate(SnapshotId id, long sequence) {

    boolean isNewerThan(final @Nullable Candidate other) {
      if (other == null) {
        return true;
      }
      final int byProgress = id.compareTo(other.id());
      if (byProgress != 0) {
        return byProgress > 0;
      }
      final int byTerm = Long.compare(id.getTerm(), other.id().getTerm());
      if (byTerm != 0) {
        return byTerm > 0;
      }
      return !id.getSnapshotIdAsString().equals(other.id().getSnapshotIdAsString())
          && sequence > other.sequence();
    }
  }
}
