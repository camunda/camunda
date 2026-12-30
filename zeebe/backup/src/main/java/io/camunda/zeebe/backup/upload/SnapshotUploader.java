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
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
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
 * Archives local snapshots on the leader's blocking I/O executor. Background and on-demand uploads
 * share one future per snapshot ID; neither waits for the other on the executor.
 *
 * <pre>
 * reserve ─▶ pending ─▶ uploading ─▶ released
 *               │  ▲        │
 *               │  └─ retry on failure unless superseded
 *               └─ superseded ─▶ retained until a newer snapshot is archived
 * </pre>
 *
 * Only the oldest superseded snapshot stays reserved, so a checkpoint between it and the pending
 * snapshot can still use it on demand. Keep the executor running until {@link #closeAsync()}
 * drains.
 */
public final class SnapshotUploader implements PersistedSnapshotListener {
  private static final Logger LOG = LoggerFactory.getLogger(SnapshotUploader.class);
  private static final Comparator<SnapshotId> PROGRESS =
      Comparator.<SnapshotId>naturalOrder().thenComparingLong(SnapshotId::getTerm);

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

  // Guarded by lock. Never complete an upload or dispatch blocking I/O under the lock.
  private final Object lock = new Object();
  private final OutageBackoff backoff =
      new OutageBackoff(Duration.ofSeconds(1), OutageBackoff.DEFAULT_MAX_BACKOFF);
  private final Map<String, CompletableFuture<SnapshotManifest>> inFlight = new HashMap<>();
  private final Set<Thread> workers = new HashSet<>();
  private boolean closing;
  private boolean backgroundRunning;
  // One for the listener until close, one per reservation from request through release, and one
  // for the background slot (which can be queued even after close has released pending).
  private int outstanding = 1;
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
                .execute(task));
  }

  SnapshotUploader(
      final int partitionId,
      final SnapshotArchive archive,
      final HistorySupplier historySupplier,
      final BackupFormatGate formatGate,
      final SnapshotUploadPolicy policy,
      final Executor executor,
      final InstantSource clock,
      final SnapshotUploadMetrics metrics,
      final BiConsumer<Duration, Runnable> retryScheduler) {
    this.partitionId = partitionId;
    this.archive = archive;
    this.historySupplier = historySupplier;
    this.formatGate = formatGate;
    this.policy = policy;
    this.executor = executor;
    this.clock = clock;
    this.metrics = metrics;
    this.retryScheduler = retryScheduler;
  }

  public CompletableFuture<Void> start(final PersistedSnapshotStore snapshotStore) {
    final ActorFuture<Boolean> registration;
    synchronized (lock) {
      if (closing || store != null) {
        return CompletableFuture.failedFuture(
            new IllegalStateException("Snapshot uploader already started or closed"));
      }
      store = snapshotStore;
      // Enqueue registration before close can enqueue removal.
      registration = snapshotStore.addSnapshotListener(this);
    }
    // Only getLatestSnapshot includes a received bootstrap snapshot.
    return registration
        .thenAccept(
            added -> snapshotStore.getLatestSnapshot().ifPresent(this::onNewSnapshot),
            Runnable::run)
        .toCompletableFuture();
  }

  @Override
  public void onNewSnapshot(final PersistedSnapshot snapshot) {
    synchronized (lock) {
      if (closing
          || !isNewer(snapshot.snapshotId())
          || !formatGate.useNewLayout()
          || !policy.shouldUploadSnapshot(
              snapshot,
              Optional.ofNullable(lastArchived).map(SnapshotManifest::uploadedAt),
              clock.instant())) {
        return;
      }
      outstanding++;
    }
    reserve(
        snapshot,
        this::onReserved,
        error -> LOG.debug("Could not reserve snapshot {}", snapshot.getId(), error));
  }

  /** Uploads regardless of the background policy, or joins an upload of the same snapshot. */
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
      outstanding++;
    }
    reserve(
        snapshot,
        reserved -> {
          upload.whenCompleteAsync((manifest, error) -> release(reserved), Runnable::run);
          try {
            executor.execute(() -> upload(snapshot, upload));
          } catch (final RejectedExecutionException e) {
            fail(snapshot, upload, e);
          }
        },
        error -> fail(snapshot, upload, error));
    return upload.copy();
  }

  public Optional<SnapshotManifest> lastArchivedSnapshot() {
    synchronized (lock) {
      return Optional.ofNullable(lastArchived);
    }
  }

  public boolean isHealthy() {
    synchronized (lock) {
      return !backoff.inOutage();
    }
  }

  /** Stops admission immediately, interrupts uploads and waits for all reservations to drain. */
  public CompletableFuture<Void> closeAsync() {
    final @Nullable Reserved queued;
    final @Nullable Reserved oldest;
    final @Nullable PersistedSnapshotStore registered;
    synchronized (lock) {
      if (closing) {
        return closed.copy();
      }
      closing = true;
      queued = pending;
      oldest = retained;
      pending = null;
      retained = null;
      registered = store;
      workers.forEach(Thread::interrupt);
    }
    release(queued);
    release(oldest);
    if (registered == null) {
      finish();
    } else {
      CompletableActorFuture.catching(() -> registered.removeSnapshotListener(this))
          .onComplete((ignored, error) -> finish(), Runnable::run);
    }
    return closed.copy();
  }

  private void onReserved(final Reserved reserved) {
    final @Nullable Reserved discarded;
    final boolean start;
    synchronized (lock) {
      if (closing || !isNewer(reserved.id())) {
        discarded = reserved;
        start = false;
      } else {
        newestAccepted = reserved.id();
        discarded = supersede(pending);
        pending = reserved;
        start = !backgroundRunning;
      }
    }
    release(discarded);
    if (start) {
      startBackground(reserved);
    }
  }

  private void startBackground(final Reserved expected) {
    synchronized (lock) {
      // Replacing or clearing pending invalidates any one-shot retry for its old reservation.
      if (backgroundRunning || pending != expected) {
        return;
      }
      backgroundRunning = true;
      outstanding++;
    }
    try {
      executor.execute(() -> runBackground(null));
    } catch (final RejectedExecutionException e) {
      runBackground(e);
    }
  }

  private void runBackground(final @Nullable RejectedExecutionException rejection) {
    final @Nullable Reserved next;
    synchronized (lock) {
      next = pending;
      pending = null;
      if (next == null) {
        backgroundRunning = false;
      }
    }
    if (next == null) {
      finish();
      return;
    }
    if (rejection != null) {
      backgroundComplete(next, rejection);
      return;
    }
    final var upload = new CompletableFuture<SnapshotManifest>();
    final @Nullable CompletableFuture<SnapshotManifest> running;
    synchronized (lock) {
      running = inFlight.putIfAbsent(next.snapshot().getId(), upload);
    }
    final var result = running == null ? upload : running;
    result.whenCompleteAsync((manifest, error) -> backgroundComplete(next, error), Runnable::run);
    if (running == null) {
      upload(next.snapshot(), upload);
    }
  }

  private void backgroundComplete(final Reserved attempted, final @Nullable Throwable error) {
    final @Nullable Reserved discarded;
    final @Nullable Duration delay;
    final @Nullable Reserved next;
    synchronized (lock) {
      backgroundRunning = false;
      if (closing || error == null || archived(attempted)) {
        backoff.onSuccess();
        metrics.setOutage(false);
        discarded = attempted;
        delay = null;
      } else {
        final var failure = backoff.onFailure();
        metrics.setOutage(true);
        if (failure.outageStarted()) {
          LOG.warn(
              "Failed to upload snapshot {} of partition {}; retrying",
              attempted.snapshot().getId(),
              partitionId,
              error);
        }
        if (pending == null) {
          pending = attempted;
          discarded = null;
          delay = failure.retryDelay();
        } else {
          discarded = supersede(attempted);
          delay = null;
        }
      }
      next = pending;
    }
    release(discarded);
    if (delay != null) {
      retryScheduler.accept(delay, () -> startBackground(attempted));
    } else if (next != null) {
      startBackground(next);
    }
    finish();
  }

  private void upload(
      final PersistedSnapshot snapshot, final CompletableFuture<SnapshotManifest> upload) {
    final SnapshotManifest manifest;
    try {
      manifest = archiveSnapshot(snapshot);
    } catch (final Throwable e) {
      final boolean shuttingDown;
      synchronized (lock) {
        shuttingDown = closing;
        inFlight.remove(snapshot.getId());
      }
      if (!shuttingDown) {
        metrics.recordError();
      }
      upload.completeExceptionally(e);
      if (e instanceof Error error) {
        throw error;
      }
      return;
    }
    final @Nullable Reserved oldest;
    final @Nullable Reserved queued;
    synchronized (lock) {
      inFlight.remove(snapshot.getId());
      if (newestArchivedId == null
          || PROGRESS.compare(snapshot.snapshotId(), newestArchivedId) >= 0) {
        newestArchivedId = snapshot.snapshotId();
        lastArchived = manifest;
        metrics.recordNewestUploadedAt(manifest.uploadedAt());
      }
      oldest = retained != null && archived(retained) ? retained : null;
      if (oldest != null) {
        retained = null;
      }
      queued = pending != null && archived(pending) ? pending : null;
      if (queued != null) {
        pending = null;
        backoff.onSuccess();
        metrics.setOutage(false);
      }
    }
    release(oldest);
    release(queued);
    upload.complete(manifest);
  }

  private SnapshotManifest archiveSnapshot(final PersistedSnapshot snapshot) {
    synchronized (lock) {
      if (closing) {
        throw closedException();
      }
      workers.add(Thread.currentThread());
    }
    try {
      final var history =
          historySupplier
              .current()
              .orElseThrow(() -> new IllegalStateException("Cluster history unavailable"));
      final var logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
      final long start = System.nanoTime();
      final var result = archive.uploadIfAbsent(logId, snapshot, Optional.of(history.historyId()));
      metrics.recordUploaded(result.uploadedBytes(), Duration.ofNanos(System.nanoTime() - start));
      return result.manifest();
    } finally {
      synchronized (lock) {
        workers.remove(Thread.currentThread());
      }
      // Do not leak a shutdown interrupt to the executor's next task.
      Thread.interrupted();
    }
  }

  private void fail(
      final PersistedSnapshot snapshot,
      final CompletableFuture<SnapshotManifest> upload,
      final Throwable error) {
    synchronized (lock) {
      inFlight.remove(snapshot.getId());
    }
    upload.completeExceptionally(error);
  }

  // Equal-progress forced snapshots can differ only in checksum; the later notification wins.
  private boolean isNewer(final SnapshotId candidate) {
    return newestAccepted == null
        || PROGRESS.compare(candidate, newestAccepted) >= 0
            && !candidate.getSnapshotIdAsString().equals(newestAccepted.getSnapshotIdAsString());
  }

  private boolean archived(final Reserved snapshot) {
    return newestArchivedId != null && PROGRESS.compare(newestArchivedId, snapshot.id()) >= 0;
  }

  /** Under lock, keep the oldest unarchived snapshot and return the reservation to release. */
  private @Nullable Reserved supersede(final @Nullable Reserved previous) {
    if (previous == null
        || archived(previous)
        || retained != null && PROGRESS.compare(retained.id(), previous.id()) <= 0) {
      return previous;
    }
    final var discarded = retained;
    retained = previous;
    return discarded;
  }

  private void reserve(
      final PersistedSnapshot snapshot,
      final Consumer<Reserved> onReserved,
      final Consumer<Throwable> onFailed) {
    metrics.recordAttemptStarted();
    CompletableActorFuture.catching(snapshot::reserve)
        .onComplete(
            (reservation, error) -> {
              if (error == null) {
                onReserved.accept(new Reserved(snapshot, reservation));
              } else {
                onFailed.accept(error);
                finish();
              }
            },
            Runnable::run);
  }

  private void release(final @Nullable Reserved reserved) {
    if (reserved != null) {
      CompletableActorFuture.catching(reserved.reservation()::release)
          .onComplete(
              (ignored, error) -> {
                if (error != null) {
                  LOG.warn("Failed to release snapshot {}", reserved.snapshot().getId(), error);
                }
                finish();
              },
              Runnable::run);
    }
  }

  private void finish() {
    synchronized (lock) {
      if (--outstanding != 0) {
        return;
      }
    }
    closed.complete(null);
  }

  private IllegalStateException closedException() {
    return new IllegalStateException(
        "Snapshot uploader of partition " + partitionId + " is closed");
  }

  private record Reserved(PersistedSnapshot snapshot, SnapshotReservation reservation) {
    SnapshotId id() {
      return snapshot.snapshotId();
    }
  }
}
