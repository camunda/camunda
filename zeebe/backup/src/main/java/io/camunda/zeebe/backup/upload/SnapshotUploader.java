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
import io.camunda.zeebe.backup.upload.OutageBackoff.FailureOutcome;
import io.camunda.zeebe.backup.upload.OutageBackoff.SuccessOutcome;
import io.camunda.zeebe.backup.upload.SnapshotArchive.UploadResult;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Leader-side uploader archiving a partition's local snapshots into {@link SnapshotArchive} on a
 * caller-supplied blocking-I/O {@link Executor}: in the background for every newly persisted
 * snapshot, and on demand via {@link #uploadNow} for backups needing a snapshot not archived yet.
 *
 * <pre>
 * onNewSnapshot ─reserve─▶ pending ─▶ uploading ─archived─▶ released
 *                           │  ▲           │
 *                           │  └──failed───┘ (retried after backoff unless superseded)
 *                           └─superseded─▶ retained ─newer snapshot archived─▶ released
 * </pre>
 *
 * <ul>
 *   <li><strong>One background slot, latest wins:</strong> at most one background upload runs at a
 *       time, and only the newest reserved snapshot waits for it.
 *   <li><strong>Reserved while needed:</strong> every snapshot is reserved before it is uploaded
 *       and released once archived. A snapshot superseded before it was archived stays reserved
 *       until a newer snapshot is archived, so a backup of a checkpoint between the two can still
 *       archive it on demand. Only the oldest such snapshot is retained.
 *   <li><strong>Coalesced:</strong> uploads of the same snapshot never run concurrently; uploading
 *       a snapshot that is uploading already joins the running upload.
 *   <li><strong>Never silently stale:</strong> failed background uploads retry with {@link
 *       OutageBackoff}, warn once per outage, and make {@link #isHealthy()} report {@code false}
 *       until a background upload succeeds again; {@link SnapshotUploadMetrics} ages the newest
 *       archived snapshot from the first attempt on.
 *   <li><strong>Clean close:</strong> {@link #closeAsync()} unregisters the listener, interrupts
 *       running uploads, and completes once every reservation is released. The executor must keep
 *       running the uploader's tasks until then.
 * </ul>
 */
public final class SnapshotUploader implements PersistedSnapshotListener {

  private static final Duration INITIAL_RETRY_DELAY = Duration.ofSeconds(1);
  private static final Logger LOG = LoggerFactory.getLogger(SnapshotUploader.class);

  private final int partitionId;
  private final SnapshotArchive archive;
  private final HistorySupplier historySupplier;
  private final BackupFormatGate formatGate;
  private final SnapshotUploadPolicy policy;
  private final Executor executor;
  private final InstantSource clock;
  private final SnapshotUploadMetrics metrics;
  private final BiConsumer<Duration, Runnable> retryScheduler;
  private final CompletableFuture<Void> closed = new CompletableFuture<>();

  private final Object lock = new Object();
  // the fields below are guarded by lock
  private final OutageBackoff backoff;
  private final Map<String, CompletableFuture<SnapshotManifest>> inFlight = new HashMap<>();
  private final Set<Thread> workers = new HashSet<>();
  private boolean closing;
  private boolean backgroundRunning;
  private int outstandingWork;
  private @Nullable PersistedSnapshotStore store;
  private @Nullable SnapshotId newestAccepted;
  private @Nullable Reserved pending;
  private @Nullable Reserved retained;
  private @Nullable SnapshotId newestArchivedId;
  private @Nullable SnapshotManifest lastArchived;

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
        (delay, task) ->
            CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS)
                .execute(task),
        new OutageBackoff(INITIAL_RETRY_DELAY, OutageBackoff.DEFAULT_MAX_BACKOFF));
  }

  /**
   * @param retryScheduler runs a task once after a delay; a retry that is due after the uploader
   *     closed or the slot moved on does nothing
   */
  SnapshotUploader(
      final int partitionId,
      final SnapshotArchive archive,
      final HistorySupplier historySupplier,
      final BackupFormatGate formatGate,
      final SnapshotUploadPolicy policy,
      final Executor executor,
      final InstantSource clock,
      final SnapshotUploadMetrics metrics,
      final BiConsumer<Duration, Runnable> retryScheduler,
      final OutageBackoff backoff) {
    this.partitionId = partitionId;
    this.archive = Objects.requireNonNull(archive, "archive");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.formatGate = Objects.requireNonNull(formatGate, "formatGate");
    this.policy = Objects.requireNonNull(policy, "policy");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.retryScheduler = Objects.requireNonNull(retryScheduler, "retryScheduler");
    this.backoff = Objects.requireNonNull(backoff, "backoff");
  }

  /**
   * Listens for snapshots persisted to {@code snapshotStore} and, once registered, uploads its
   * latest snapshot: the listener only reports snapshots persisted later, and a received bootstrap
   * snapshot is only exposed via {@link PersistedSnapshotStore#getLatestSnapshot()}, not among the
   * available snapshots.
   */
  public CompletableFuture<Void> start(final PersistedSnapshotStore snapshotStore) {
    synchronized (lock) {
      if (closing || store != null) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("Expected a new snapshot uploader to start, but it is not"));
      }
      store = snapshotStore;
    }
    final var started = new CompletableFuture<Void>();
    snapshotStore
        .addSnapshotListener(this)
        .onComplete(
            (added, error) -> {
              if (error != null) {
                started.completeExceptionally(error);
              } else {
                snapshotStore.getLatestSnapshot().ifPresent(this::onNewSnapshot);
                started.complete(null);
              }
            },
            Runnable::run);
    return started;
  }

  @Override
  public void onNewSnapshot(final PersistedSnapshot snapshot) {
    final Optional<Instant> lastArchivedAt;
    synchronized (lock) {
      if (closing || !isNewer(snapshot.snapshotId(), newestAccepted)) {
        return;
      }
      lastArchivedAt = Optional.ofNullable(lastArchived).map(SnapshotManifest::uploadedAt);
    }
    if (!formatGate.useNewLayout()
        || !policy.shouldUploadSnapshot(snapshot, lastArchivedAt, clock.instant())) {
      return;
    }
    metrics.recordAttemptStarted();
    reserve(snapshot, this::onReserved, error -> {});
  }

  /**
   * Uploads {@code snapshot} now regardless of the upload policy, or joins its running upload. Used
   * by backups that need a local snapshot which is not archived yet.
   */
  public CompletableFuture<SnapshotManifest> uploadNow(final PersistedSnapshot snapshot) {
    final var upload = new CompletableFuture<SnapshotManifest>();
    synchronized (lock) {
      if (closing) {
        return CompletableFuture.failedFuture(closedException());
      }
      final var running = inFlight.putIfAbsent(snapshot.getId(), upload);
      if (running != null) {
        return running.copy();
      }
    }
    metrics.recordAttemptStarted();
    reserve(
        snapshot,
        reserved ->
            submit(
                () -> uploadOnDemand(reserved, upload),
                () -> {
                  settle(snapshot.getId(), upload, null, closedException());
                  release(reserved);
                }),
        error -> settle(snapshot.getId(), upload, null, error));
    return upload.copy();
  }

  /** Returns the newest snapshot archived by this uploader, if any. */
  public Optional<SnapshotManifest> lastArchivedSnapshot() {
    synchronized (lock) {
      return Optional.ofNullable(lastArchived);
    }
  }

  /** Returns {@code false} while background uploads fail or wait for the cluster history. */
  public boolean isHealthy() {
    synchronized (lock) {
      return !backoff.inOutage();
    }
  }

  /**
   * Stops listening for snapshots, interrupts running uploads, and completes once every reservation
   * taken by this uploader is released.
   */
  public CompletableFuture<Void> closeAsync() {
    final List<Reserved> toRelease = new ArrayList<>();
    final @Nullable PersistedSnapshotStore registeredStore;
    synchronized (lock) {
      if (closing) {
        return closed.copy();
      }
      closing = true;
      outstandingWork++; // released by finishWork() below, once the releases are issued
      addIfPresent(toRelease, pending);
      addIfPresent(toRelease, retained);
      pending = null;
      retained = null;
      registeredStore = store;
      workers.forEach(Thread::interrupt);
    }
    if (registeredStore != null) {
      registeredStore.removeSnapshotListener(this);
    }
    toRelease.forEach(this::release);
    finishWork();
    return closed.copy();
  }

  private void onReserved(final Reserved reserved) {
    final List<Reserved> toRelease = new ArrayList<>();
    final boolean startBackground;
    synchronized (lock) {
      if (closing || !isNewer(reserved.id(), newestAccepted)) {
        toRelease.add(reserved);
        startBackground = false;
      } else {
        newestAccepted = reserved.id();
        if (pending != null) {
          supersedeLocked(pending, toRelease);
        }
        // a newer snapshot is attempted right away instead of waiting for a scheduled retry
        pending = reserved;
        startBackground = !backgroundRunning;
        backgroundRunning = true;
      }
    }
    toRelease.forEach(this::release);
    if (startBackground) {
      submitBackground();
    }
  }

  private void onRetryDue() {
    synchronized (lock) {
      if (closing || backgroundRunning || pending == null) {
        return;
      }
      backgroundRunning = true;
    }
    submitBackground();
  }

  private void submitBackground() {
    submit(
        this::drainBackground,
        () -> {
          final @Nullable Reserved dropped;
          synchronized (lock) {
            dropped = pending;
            pending = null;
            backgroundRunning = false;
          }
          if (dropped != null) {
            release(dropped);
          }
        });
  }

  private void drainBackground() {
    @Nullable Reserved next = takePendingOrStop();
    while (next != null) {
      final @Nullable Attempt attempt = attemptOrJoin(next);
      if (attempt == null) {
        return;
      }
      next = onBackgroundAttempt(next, attempt) ? takePendingOrStop() : null;
    }
  }

  private @Nullable Reserved takePendingOrStop() {
    synchronized (lock) {
      final @Nullable Reserved next = closing ? null : pending;
      pending = null;
      backgroundRunning = next != null;
      return next;
    }
  }

  /**
   * Uploads a background snapshot, or returns {@code null} if it is uploading on demand already:
   * the background slot then continues once that upload settles, without blocking this thread,
   * which the running upload may need on a bounded executor.
   */
  private @Nullable Attempt attemptOrJoin(final Reserved reserved) {
    final String snapshotId = reserved.snapshot().getId();
    final HistoryInfo history;
    try {
      history = currentHistory(snapshotId);
    } catch (final RuntimeException e) {
      return new Attempt.Failed(e);
    }
    final var upload = new CompletableFuture<SnapshotManifest>();
    final @Nullable CompletableFuture<SnapshotManifest> running;
    synchronized (lock) {
      running = inFlight.putIfAbsent(snapshotId, upload);
      if (running != null) {
        outstandingWork++;
      }
    }
    if (running != null) {
      running.whenComplete((manifest, error) -> continueAfterJoin(reserved, error));
      return null;
    }
    try {
      settle(snapshotId, upload, upload(reserved.snapshot(), history), null);
      return new Attempt.Archived();
    } catch (final RuntimeException e) {
      settle(snapshotId, upload, null, e);
      return new Attempt.Failed(e);
    }
  }

  private void continueAfterJoin(final Reserved reserved, final @Nullable Throwable error) {
    try {
      if (onBackgroundAttempt(
          reserved, error == null ? new Attempt.Archived() : new Attempt.Failed(error))) {
        submitBackground();
      }
    } finally {
      finishWork();
    }
  }

  /**
   * Applies a background attempt's outcome and returns whether the background slot moves on to the
   * pending snapshot; otherwise the slot is free again.
   */
  private boolean onBackgroundAttempt(final Reserved attempted, final Attempt attempt) {
    final List<Reserved> toRelease = new ArrayList<>();
    @Nullable Duration retryDelay = null;
    final @Nullable SuccessOutcome success;
    final @Nullable FailureOutcome failure;
    final boolean wasClosing;
    synchronized (lock) {
      wasClosing = closing;
      success = attempt instanceof Attempt.Archived ? backoff.onSuccess() : null;
      failure = success == null ? backoff.onFailure() : null;
      if (failure == null || closing) {
        toRelease.add(attempted);
      } else if (pending != null) {
        supersedeLocked(attempted, toRelease);
      } else {
        pending = attempted;
        backgroundRunning = false;
        retryDelay = failure.retryDelay();
      }
    }
    toRelease.forEach(this::release);
    if (success != null && success.recovered()) {
      LOG.info(
          "Snapshot uploads of partition {} recovered after {} failed attempt(s)",
          partitionId,
          success.previousFailures());
    } else if (attempt instanceof final Attempt.Failed failed) {
      final String snapshotId = attempted.snapshot().getId();
      if (!wasClosing && failure != null && failure.outageStarted()) {
        LOG.warn(
            "Failed to upload snapshot {} of partition {}; retrying, and logging further failures"
                + " at debug level until an upload succeeds",
            snapshotId,
            partitionId,
            failed.error());
      } else {
        LOG.debug(
            "Failed to upload snapshot {} of partition {}",
            snapshotId,
            partitionId,
            failed.error());
      }
    }
    if (retryDelay != null) {
      retryScheduler.accept(retryDelay, this::onRetryDue);
    }
    return retryDelay == null;
  }

  private void uploadOnDemand(
      final Reserved reserved, final CompletableFuture<SnapshotManifest> upload) {
    final String snapshotId = reserved.snapshot().getId();
    try {
      settle(snapshotId, upload, upload(reserved.snapshot(), currentHistory(snapshotId)), null);
    } catch (final RuntimeException e) {
      settle(snapshotId, upload, null, e);
    } finally {
      release(reserved);
    }
  }

  private HistoryInfo currentHistory(final String snapshotId) {
    return historySupplier
        .current()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "Expected cluster history to upload snapshot %s, but there is none yet"
                        .formatted(snapshotId)));
  }

  private SnapshotManifest upload(final PersistedSnapshot snapshot, final HistoryInfo history) {
    final long startNanos = System.nanoTime();
    final var logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
    final UploadResult result;
    try {
      result = archive.uploadIfAbsent(logId, snapshot, Optional.of(history.historyId()));
    } catch (final RuntimeException e) {
      metrics.recordError();
      throw e;
    }
    metrics.recordUploaded(
        result.uploadedBytes(),
        result.alreadyPresent(),
        Duration.ofNanos(System.nanoTime() - startNanos));
    onArchived(snapshot.snapshotId(), result.manifest());
    return result.manifest();
  }

  /** Tracks the newest archived snapshot and releases a retained snapshot it supersedes. */
  private void onArchived(final SnapshotId snapshotId, final SnapshotManifest manifest) {
    @Nullable Reserved toRelease = null;
    synchronized (lock) {
      if (newestArchivedId == null || snapshotId.compareTo(newestArchivedId) >= 0) {
        newestArchivedId = snapshotId;
        lastArchived = manifest;
        metrics.recordNewestUploadedAt(manifest.uploadedAt());
      }
      if (retained != null && snapshotId.compareTo(retained.id()) >= 0) {
        toRelease = retained;
        retained = null;
      }
    }
    if (toRelease != null) {
      release(toRelease);
    }
  }

  /**
   * Keeps the oldest snapshot superseded before it was archived reserved, unless a snapshot at
   * least as new is archived already, and releases every other superseded snapshot.
   */
  private void supersedeLocked(final Reserved superseded, final List<Reserved> toRelease) {
    if (newestArchivedId != null && newestArchivedId.compareTo(superseded.id()) >= 0) {
      toRelease.add(superseded);
    } else if (retained == null) {
      retained = superseded;
    } else if (superseded.id().compareTo(retained.id()) < 0) {
      toRelease.add(retained);
      retained = superseded;
    } else {
      toRelease.add(superseded);
    }
  }

  /** Completes an upload, so later uploads of the same snapshot start their own. */
  private void settle(
      final String snapshotId,
      final CompletableFuture<SnapshotManifest> upload,
      final @Nullable SnapshotManifest manifest,
      final @Nullable Throwable error) {
    synchronized (lock) {
      inFlight.remove(snapshotId, upload);
    }
    if (error == null) {
      upload.complete(manifest);
    } else {
      upload.completeExceptionally(error);
    }
  }

  /**
   * Runs {@code task} on the executor, so closing can interrupt it and waits for it; runs {@code
   * onRejected} instead if the executor rejects it or the uploader closed before it started.
   */
  private void submit(final Runnable task, final Runnable onRejected) {
    synchronized (lock) {
      outstandingWork++;
    }
    try {
      executor.execute(
          () -> {
            try {
              if (enterWorker()) {
                task.run();
              } else {
                onRejected.run();
              }
            } finally {
              exitWorker();
              finishWork();
            }
          });
    } catch (final RejectedExecutionException e) {
      LOG.debug("Snapshot upload task of partition {} was rejected", partitionId, e);
      try {
        onRejected.run();
      } finally {
        finishWork();
      }
    }
  }

  /**
   * Reserves {@code snapshot} and calls exactly one of the callbacks, which must not block: the
   * reservation completes on the snapshot store's actor.
   */
  private void reserve(
      final PersistedSnapshot snapshot,
      final Consumer<Reserved> onReserved,
      final Consumer<Throwable> onFailed) {
    synchronized (lock) {
      outstandingWork++;
    }
    try {
      snapshot
          .reserve()
          .onComplete(
              (reservation, error) -> {
                try {
                  if (error == null) {
                    onReserved.accept(new Reserved(snapshot, reservation));
                  } else {
                    LOG.debug("Could not reserve snapshot {} for upload", snapshot.getId(), error);
                    onFailed.accept(error);
                  }
                } finally {
                  finishWork();
                }
              },
              Runnable::run);
    } catch (final RuntimeException e) {
      try {
        onFailed.accept(e);
      } finally {
        finishWork();
      }
    }
  }

  private void release(final Reserved reserved) {
    synchronized (lock) {
      outstandingWork++;
    }
    try {
      reserved.reservation().release().onComplete((ignored, error) -> finishWork(), Runnable::run);
    } catch (final RuntimeException e) {
      LOG.debug("Failed to release snapshot {}", reserved.snapshot().getId(), e);
      finishWork();
    }
  }

  private void finishWork() {
    final boolean done;
    synchronized (lock) {
      done = --outstandingWork == 0 && closing;
    }
    if (done) {
      closed.complete(null);
    }
  }

  private boolean enterWorker() {
    synchronized (lock) {
      return !closing && workers.add(Thread.currentThread());
    }
  }

  private void exitWorker() {
    synchronized (lock) {
      workers.remove(Thread.currentThread());
    }
    // closing may have interrupted this thread; the executor must not inherit the interrupt
    Thread.interrupted();
  }

  private IllegalStateException closedException() {
    return new IllegalStateException(
        "Expected snapshot uploader of partition %d to be open, but it is closed"
            .formatted(partitionId));
  }

  private static void addIfPresent(final List<Reserved> list, final @Nullable Reserved reserved) {
    if (reserved != null) {
      list.add(reserved);
    }
  }

  /**
   * Orders snapshots by progress, then term. Equal-progress snapshots with different IDs, e.g. a
   * forced snapshot differing only in its checksum suffix, restore the same state, so the later
   * notification wins.
   */
  private static boolean isNewer(final SnapshotId candidate, final @Nullable SnapshotId other) {
    if (other == null) {
      return true;
    }
    final int byProgress = candidate.compareTo(other);
    if (byProgress != 0) {
      return byProgress > 0;
    }
    final int byTerm = Long.compare(candidate.getTerm(), other.getTerm());
    return byTerm > 0
        || byTerm == 0 && !candidate.getSnapshotIdAsString().equals(other.getSnapshotIdAsString());
  }

  private record Reserved(PersistedSnapshot snapshot, SnapshotReservation reservation) {
    SnapshotId id() {
      return snapshot.snapshotId();
    }
  }

  private sealed interface Attempt {
    record Archived() implements Attempt {}

    record Failed(Throwable error) implements Attempt {}
  }
}
