/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.backup.upload.OutageBackoff;
import io.camunda.zeebe.backup.upload.UploadGapException;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ScheduledTimer;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-shot leader actor driving periodic continuous log uploads and on-demand backup catch-up for a
 * single partition.
 *
 * <p>Each upload run executes {@link LogUploader#uploadUpTo(long)} on its own daemon platform
 * thread, so blocking journal reads and object-store network I/O never block actor threads, cold
 * mmap page faults never pin a shared virtual-thread carrier, and an idle partition holds no thread
 * at all. CPU-heavy zstd encoding is handed from that thread to the physical tenant's {@link
 * BackupCompressor}, which bounds it broker-wide on attributable platform threads. At most one run
 * is active per partition: concurrent on-demand {@link #uploadUpTo(long)} requests queue and
 * coalesce on the actor. Each periodic tick snapshots the partition's current commit index so
 * sustained writes cannot starve on-demand requests.
 *
 * <p>On object-store failures, retries back off exponentially up to {@link
 * OutageBackoff#DEFAULT_MAX_BACKOFF}, logging once on outage entry, once on initial gap detection,
 * and once on recovery while updating {@link LogUploadMetrics}. If the backup store does not expose
 * an object store at all ({@link ObjectStoreUnsupportedException}), periodic uploads stop for good
 * after one warning instead of retrying; on-demand requests still fail with that exception. On role
 * step-down or shutdown, pending timers and queued requests are failed and the active run's thread
 * is interrupted. Actor closure waits for the worker to exit for at most {@code drainTimeout}, so a
 * worker stuck in uninterruptible I/O cannot wedge step-down; {@code onClose} is closed only once
 * the worker has exited.
 */
public final class LogUploadService extends Actor {

  public static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(10);

  /** Delays the first periodic upload by a uniform random fraction of the upload interval. */
  public static final UnaryOperator<Duration> INITIAL_JITTER =
      interval -> OutageBackoff.initialJitter(interval, ThreadLocalRandom.current());

  private static final Logger LOG = LoggerFactory.getLogger(LogUploadService.class);

  /** The actor scheduler truncates timer delays to whole milliseconds. */
  private static final Duration MIN_TIMER_DELAY = Duration.ofMillis(1);

  private final int partitionId;
  private final LogUploader uploader;
  private final ThreadFactory workerThreads;
  private final LogUploadMetrics metrics;
  private final @Nullable Duration logUploadInterval;
  private final LongSupplier commitIndexSupplier;
  private final @Nullable OutageBackoff backoff;
  private final Duration drainTimeout;
  private final UnaryOperator<Duration> initialTickDelay;
  private final AutoCloseable onClose;

  private final AtomicBoolean closedOrClosing = new AtomicBoolean(false);
  private final AtomicBoolean resourceClosed = new AtomicBoolean(false);
  private final List<PendingOnDemand> pendingOnDemand = new ArrayList<>();
  private @Nullable ActiveRun activeRun;
  private @Nullable ScheduledTimer nextTickTimer;
  private boolean periodicPending;
  private boolean periodicUploadsStopped;
  private boolean gapLogged;
  private volatile boolean closing;

  /**
   * @param logUploadInterval null for on-demand uploads only, without a timer
   * @param initialTickDelay maps the upload interval to the delay before the first periodic upload;
   *     {@link #INITIAL_JITTER} desynchronizes the periodic uploads of all partitions
   */
  public LogUploadService(
      final int partitionId,
      final LogUploader uploader,
      final LogUploadMetrics metrics,
      final @Nullable Duration logUploadInterval,
      final LongSupplier commitIndexSupplier,
      final UnaryOperator<Duration> initialTickDelay,
      final AutoCloseable onClose) {
    this(
        partitionId,
        uploader,
        metrics,
        logUploadInterval,
        commitIndexSupplier,
        OutageBackoff.DEFAULT_MAX_BACKOFF,
        DEFAULT_DRAIN_TIMEOUT,
        initialTickDelay,
        onClose);
  }

  LogUploadService(
      final int partitionId,
      final LogUploader uploader,
      final LogUploadMetrics metrics,
      final Duration logUploadInterval,
      final LongSupplier commitIndexSupplier,
      final Duration maxBackoff,
      final Duration drainTimeout,
      final Random random,
      final AutoCloseable onClose) {
    this(
        partitionId,
        uploader,
        metrics,
        logUploadInterval,
        commitIndexSupplier,
        maxBackoff,
        drainTimeout,
        interval -> OutageBackoff.initialJitter(interval, random),
        onClose);
  }

  private LogUploadService(
      final int partitionId,
      final LogUploader uploader,
      final LogUploadMetrics metrics,
      final @Nullable Duration logUploadInterval,
      final LongSupplier commitIndexSupplier,
      final Duration maxBackoff,
      final Duration drainTimeout,
      final UnaryOperator<Duration> initialTickDelay,
      final AutoCloseable onClose) {
    super(buildActorName("LogUploader", partitionId));
    this.partitionId = partitionId;
    this.uploader = Objects.requireNonNull(uploader, "uploader");
    workerThreads =
        Thread.ofPlatform()
            .daemon(true)
            .name("zeebe-log-upload-p" + partitionId + "-", 0)
            .factory();
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.logUploadInterval = logUploadInterval;
    this.commitIndexSupplier = Objects.requireNonNull(commitIndexSupplier, "commitIndexSupplier");
    backoff = logUploadInterval == null ? null : new OutageBackoff(logUploadInterval, maxBackoff);
    this.drainTimeout = Objects.requireNonNull(drainTimeout, "drainTimeout");
    this.initialTickDelay = Objects.requireNonNull(initialTickDelay, "initialTickDelay");
    this.onClose = Objects.requireNonNull(onClose, "onClose");
  }

  @Override
  protected void onActorStarted() {
    if (logUploadInterval == null) {
      return;
    }
    final Duration initialDelay = initialTickDelay.apply(logUploadInterval);
    LOG.debug(
        "Started continuous log uploader for partition {} (interval={}, initialDelay={})",
        partitionId,
        logUploadInterval,
        initialDelay);
    scheduleNextTick(initialDelay);
  }

  @Override
  protected void onActorCloseRequested() {
    beginClosing();
  }

  @Override
  protected void onActorClosing() {
    beginClosing();
    final ActiveRun running = activeRun;
    if (running == null) {
      closeResourceQuietly();
      return;
    }
    // Resources stay open until the worker exits, as it may still use them after the timeout.
    final var drained = new CompletableFuture<Void>();
    running
        .workerExited()
        .onComplete(
            (ignored, err) -> {
              closeResourceQuietly();
              drained.complete(null);
            },
            Runnable::run);
    // The JDK timer fires during the CLOSING phase, unlike actor.schedule, and is cancelled once
    // the worker exits in time.
    final var drainGate = new CompletableActorFuture<@Nullable Void>();
    drained
        .completeOnTimeout(null, drainTimeout.toMillis(), TimeUnit.MILLISECONDS)
        .thenRunAsync(
            () -> {
              if (!running.workerExited().isDone()) {
                LOG.warn(
                    "In-flight log upload worker on partition {} did not exit within {}; continuing step-down and closing resources once it exits",
                    partitionId,
                    drainTimeout);
              }
              drainGate.complete(null);
            },
            Runnable::run);
    actor.runOnCompletionBlockingCurrentPhase(drainGate, (ignored, err) -> {});
  }

  /**
   * Eagerly cancels pending timers, rejects new on-demand requests, and interrupts any in-flight
   * upload worker when Raft signals an upcoming role transition, before formal teardown starts.
   */
  public void cancelInFlight() {
    closedOrClosing.set(true);
    try {
      actor.run(this::beginClosing);
    } catch (final RuntimeException ignored) {
      // Actor already closed.
    }
  }

  /**
   * Triggers an on-demand catch-up upload through {@code targetIndex} (inclusive). Requests queue
   * and coalesce on this actor so at most one upload runs per partition at a time.
   */
  public ActorFuture<UploadResult> uploadUpTo(final long targetIndex) {
    return uploadUpTo(targetIndex, 0L);
  }

  public ActorFuture<UploadResult> uploadUpTo(final long targetIndex, final long replayStart) {
    final ActorFuture<UploadResult> result = new CompletableActorFuture<>();
    if (closedOrClosing.get()) {
      result.completeExceptionally(closingException());
      return result;
    }
    final ActorFuture<Void> submitted;
    try {
      submitted =
          actor.call(
              () -> {
                if (closing) {
                  result.completeExceptionally(closingException());
                  return;
                }
                pendingOnDemand.add(new PendingOnDemand(targetIndex, replayStart, result));
                maybeStartNextRun();
              });
    } catch (final RuntimeException e) {
      result.completeExceptionally(e);
      return result;
    }
    // Completing the thread-safe result must not depend on the calling actor staying open.
    submitted.onComplete(
        (ignored, err) -> {
          if (err != null && !result.isDone()) {
            result.completeExceptionally(err);
          }
        },
        Runnable::run);
    return result;
  }

  ActorFuture<Integer> pendingOnDemandCount() {
    return actor.call(pendingOnDemand::size);
  }

  ActorFuture<Boolean> isGapLogged() {
    return actor.call(() -> gapLogged);
  }

  ActorFuture<Boolean> isPeriodicPending() {
    return actor.call(() -> periodicPending);
  }

  ActorFuture<Boolean> isPeriodicUploadsStopped() {
    return actor.call(() -> periodicUploadsStopped);
  }

  private void beginClosing() {
    closedOrClosing.set(true);
    closing = true;
    periodicPending = false;
    cancelNextTick();
    failPendingOnDemand(closingException());
    if (activeRun != null) {
      activeRun.cancel();
    }
  }

  private void scheduleNextTick(final Duration delay) {
    if (closing || periodicUploadsStopped) {
      return;
    }
    cancelNextTick();
    if (delay.isZero()) {
      actor.submit(this::onPeriodicTimerFired);
    } else {
      // A positive sub-millisecond delay would be truncated to 0 ms and re-fire in a tight loop.
      final var timerDelay = delay.compareTo(MIN_TIMER_DELAY) < 0 ? MIN_TIMER_DELAY : delay;
      nextTickTimer = actor.schedule(timerDelay, this::onPeriodicTimerFired);
    }
  }

  private void onPeriodicTimerFired() {
    nextTickTimer = null;
    if (closing || periodicUploadsStopped) {
      return;
    }
    periodicPending = true;
    // Maintain a fixed tick cadence while healthy so long uploads trigger an immediate follow-up
    // tick on completion instead of adding a full idle interval after completion.
    if (logUploadInterval != null && Objects.requireNonNull(backoff).consecutiveFailures() == 0) {
      scheduleNextTick(logUploadInterval);
    }
    maybeStartNextRun();
  }

  private void maybeStartNextRun() {
    if (closing || activeRun != null) {
      return;
    }
    final boolean servingPeriodic = periodicPending;
    final List<PendingOnDemand> attached = List.copyOf(pendingOnDemand);
    if (!servingPeriodic && attached.isEmpty()) {
      return;
    }
    pendingOnDemand.clear();
    periodicPending = false;

    final long periodicTarget =
        servingPeriodic ? Math.max(0L, commitIndexSupplier.getAsLong()) : 0L;
    final var run = new ActiveRun(partitionId, periodicTarget, servingPeriodic, attached);
    activeRun = run;

    try {
      run.start(workerThreads, uploader);
    } catch (final RuntimeException e) {
      activeRun = null;
      run.failImmediately(e);
      if (servingPeriodic) {
        handlePeriodicFailure(e);
      }
      return;
    }
    actor.runOnCompletion(run.workerExited(), (ignored, err) -> onRunCompleted(run));
  }

  private void onRunCompleted(final ActiveRun run) {
    if (activeRun == run) {
      activeRun = null;
    }
    if (closing) {
      failPendingOnDemand(closingException());
      return;
    }
    if (run.isPeriodic()) {
      final Throwable err = run.failure();
      if (err == null) {
        handlePeriodicSuccess();
      } else {
        handlePeriodicFailure(err);
      }
    }
    maybeStartNextRun();
  }

  private void handlePeriodicSuccess() {
    final var outcome = Objects.requireNonNull(backoff).onSuccess();
    gapLogged = false;
    metrics.setOutage(false);
    if (outcome.recovered()) {
      LOG.info(
          "Backup log upload recovered on partition {} after {} consecutive failure(s)",
          partitionId,
          outcome.previousFailures());
    }
    if (nextTickTimer == null) {
      scheduleNextTick(outcome.nextDelay());
    }
  }

  private void handlePeriodicFailure(final Throwable cause) {
    if (cause instanceof CancellationException && closing) {
      return;
    }
    if (cause instanceof ObjectStoreUnsupportedException) {
      stopPeriodicUploads(cause);
      return;
    }
    periodicPending = false;
    cancelNextTick();
    metrics.recordError();
    metrics.setOutage(true);
    final var outcome = Objects.requireNonNull(backoff).onFailure();
    if (cause instanceof UploadGapException) {
      if (!gapLogged) {
        gapLogged = true;
        LOG.error(
            "Unrecoverable backup log gap detected on partition {}; log compaction is held and disk usage will grow until the gap is resolved. Retrying in {} to recheck",
            partitionId,
            outcome.retryDelay(),
            cause);
      } else {
        LOG.debug(
            "Backup log gap still present on partition {} (attempt #{}, next check in {}): {}",
            partitionId,
            outcome.consecutiveFailures(),
            outcome.retryDelay(),
            cause.getMessage());
      }
    } else {
      gapLogged = false;
      if (outcome.outageStarted()) {
        LOG.warn(
            "Backup log upload failed on partition {}; entering outage backoff (first retry in {})",
            partitionId,
            outcome.retryDelay(),
            cause);
      } else {
        LOG.debug(
            "Backup log upload still failing on partition {} (failure #{}, next retry in {}): {}",
            partitionId,
            outcome.consecutiveFailures(),
            outcome.retryDelay(),
            cause.getMessage());
      }
    }
    scheduleNextTick(outcome.retryDelay());
  }

  private void stopPeriodicUploads(final Throwable cause) {
    periodicPending = false;
    cancelNextTick();
    if (!periodicUploadsStopped) {
      periodicUploadsStopped = true;
      LOG.warn("Stopping periodic backup log uploads on partition {}", partitionId, cause);
    }
  }

  private void cancelNextTick() {
    if (nextTickTimer != null) {
      nextTickTimer.cancel();
      nextTickTimer = null;
    }
  }

  private void failPendingOnDemand(final Throwable cause) {
    if (pendingOnDemand.isEmpty()) {
      return;
    }
    final var pending = List.copyOf(pendingOnDemand);
    pendingOnDemand.clear();
    for (final PendingOnDemand req : pending) {
      if (!req.future().isDone()) {
        req.future().completeExceptionally(cause);
      }
    }
  }

  private IllegalStateException closingException() {
    return closingException(partitionId);
  }

  private static IllegalStateException closingException(final int partitionId) {
    return new IllegalStateException(
        "LogUploadService for partition " + partitionId + " is closing");
  }

  private void closeResourceQuietly() {
    if (!resourceClosed.compareAndSet(false, true)) {
      return;
    }
    // Removes this leadership's meters, so the next leadership's service can register its own.
    metrics.close();
    try {
      onClose.close();
    } catch (final Exception e) {
      LOG.warn("Failed to close log uploader resources on partition {}", partitionId, e);
    }
  }

  private record PendingOnDemand(
      long targetIndex, long replayStart, ActorFuture<UploadResult> future) {}

  /**
   * One-shot upload run on its own worker thread. {@link #cancel()} interrupts that thread, and
   * {@link #workerExited()} completes only once the thread has left {@link
   * LogUploader#uploadUpTo(long)}, after completing the attached callers.
   */
  private static final class ActiveRun {

    private final int partitionId;
    private final long periodicTarget;
    private final boolean periodic;
    private final List<PendingOnDemand> callers;
    private final CompletableActorFuture<Boolean> workerExited = new CompletableActorFuture<>();
    private final Object stateLock = new Object();

    private @Nullable Thread workerThread;
    private boolean cancelled;
    private volatile @Nullable UploadResult result;
    private volatile @Nullable Throwable failure;

    ActiveRun(
        final int partitionId,
        final long periodicTarget,
        final boolean periodic,
        final List<PendingOnDemand> callers) {
      this.partitionId = partitionId;
      this.periodicTarget = periodicTarget;
      this.periodic = periodic;
      this.callers = callers;
    }

    void start(final ThreadFactory threads, final LogUploader logUploader) {
      final Thread thread = threads.newThread(() -> execute(logUploader));
      synchronized (stateLock) {
        workerThread = thread;
      }
      thread.start();
    }

    void failImmediately(final Throwable cause) {
      failure = cause;
      completeCallers();
      workerExited.complete(Boolean.TRUE);
    }

    private void execute(final LogUploader logUploader) {
      try {
        synchronized (stateLock) {
          if (cancelled) {
            throw new CancellationException("Log upload cancelled before start");
          }
        }
        long targetIndex = periodicTarget;
        long replayStart = periodic ? 0L : callers.getFirst().replayStart();
        for (final var caller : callers) {
          targetIndex = Math.max(targetIndex, caller.targetIndex());
          replayStart = Math.min(replayStart, caller.replayStart());
        }
        result = logUploader.uploadUpTo(targetIndex, replayStart);
      } catch (final Throwable t) {
        failure = t;
      } finally {
        synchronized (stateLock) {
          workerThread = null;
        }
        // Complete attached on-demand callers directly so shutdown never leaves callers pending
        // even if the actor closes before the actor completion callback runs.
        completeCallers();
        workerExited.complete(Boolean.TRUE);
      }
    }

    void cancel() {
      synchronized (stateLock) {
        cancelled = true;
        if (workerThread != null) {
          workerThread.interrupt();
        }
      }
    }

    void completeCallers() {
      final Throwable err = failure;
      final UploadResult res = result;
      for (final PendingOnDemand req : callers) {
        if (req.future().isDone()) {
          continue;
        }
        if (err != null) {
          req.future().completeExceptionally(err);
        } else if (res != null) {
          req.future().complete(res);
        } else {
          req.future().completeExceptionally(closingException(partitionId));
        }
      }
    }

    ActorFuture<Boolean> workerExited() {
      return workerExited;
    }

    boolean isPeriodic() {
      return periodic;
    }

    @Nullable Throwable failure() {
      return failure;
    }
  }
}
