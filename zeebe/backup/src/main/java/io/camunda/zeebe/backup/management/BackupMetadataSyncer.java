/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import static com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES;
import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.zeebe.backup.api.BackupMetadataSnapshot;
import io.camunda.zeebe.backup.api.BackupRange;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.Checkpoint;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.metrics.BackupMetadataSyncerMetrics;
import io.camunda.zeebe.backup.upload.HistorySupplier;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.OutageBackoff;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.ScheduledTimer;
import io.camunda.zeebe.util.CloseableSilently;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.SequencedCollection;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes a partition's checkpoint metadata and backup ranges as a JSON file to the backup store.
 *
 * <p>One instance serves one partition and belongs to that partition's {@link BackupService} actor.
 * {@link #store}, {@link #storeInBackground}, {@link #record}, and {@link #storeLatest} may be
 * called from any thread: they hand the committed {@link BackupMetadataSnapshot} to the actor,
 * which owns all upload state and serializes a snapshot only when it starts writing it, so callers
 * such as the stream processor never pay for serialization, and snapshots replaced before their
 * write never are serialized.
 *
 * <p>Snapshots are ordered by revision, not by arrival: the actor keeps the newest snapshot it
 * received, and every write, including a retry, writes that newest one, even if it was only {@link
 * #record recorded} after the write was queued. At most one write is in flight. A snapshot stored
 * while a write is in flight or backing off replaces the pending one, so intermediate states are
 * coalesced. Each future returned by {@link #store} settles with the first write that covers its
 * snapshot: it completes when that write succeeds and fails as soon as that write fails. A failed
 * write keeps its snapshot pending, unless a newer one replaced it, and retries with backoff until
 * a write succeeds or the syncer is closed. New snapshots wait for a running backoff instead of
 * resetting it; only {@link #storeLatest} ends it early, keeping its delay for the next failure.
 * Likewise, a failed write does not back off if callers queued behind it wait for the pending
 * snapshot, such as a manual sync arriving during a background retry: that one is written at once.
 * Once a write failed, writes continue until the newest snapshot received, even one only recorded,
 * is written, so the stored metadata catches up with the partition's state.
 *
 * <pre>
 *          store            succeeded, nothing pending
 *   IDLE ──────────▶ WRITING ───────────────────────────▶ IDLE
 *                    │  ▲  ├─ succeeded, newer payload pending ─▶ WRITING
 *                    │  │  └─ failed, callers wait for pending ──▶ WRITING
 *             failed │  │ retry timer fired, or storeLatest
 *                    ▼  │
 *                 BACKING OFF
 * </pre>
 *
 * <p>Ordering only holds within one instance, that is within one leader term on one broker. Every
 * leader term, on this broker or another one, writes through a new instance, and stores overwrite
 * the file unconditionally, so a write the previous term issued may land after this term's write;
 * the file then shows the previous term's older state until this partition writes again. Step-down
 * does not wait for metadata writes: {@link #close()} stops retries but does not wait for a write
 * already in flight. Within one instance, a stalled write holds back every later one, so it cannot
 * overwrite newer metadata when it finally completes. Only a write the store reported as failed,
 * such as on a client-side timeout, while it still applies it later can land after the retry that
 * replaced it; the file then shows the older state until the next write, the same window as after a
 * leader change.
 *
 * <p>A write the store neither completes nor fails, such as on a hung NFS mount, holds back every
 * later one. Once it has been in flight for {@link #STALLED_WRITE_THRESHOLD}, the syncer reports
 * the metadata as behind and logs a warning, until the write completes. While writes keep failing,
 * it logs a warning when the outage starts and again every {@link #OUTAGE_WARN_INTERVAL}.
 *
 * <p>Fencing a previous leader's write that lands after this term's, with conditional writes on the
 * store, is tracked in #73305.
 */
public final class BackupMetadataSyncer implements AutoCloseable {

  /**
   * Ignores unknown properties so that a broker can still read metadata written by a newer version
   * that added fields, for example after a downgrade or during a rolling update. Without this, the
   * metadata would be dropped as unparsable.
   */
  public static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new Jdk8Module())
          .registerModule(new JavaTimeModule())
          .disable(WRITE_DATES_AS_TIMESTAMPS)
          .disable(FAIL_ON_UNKNOWN_PROPERTIES);

  static final Duration INITIAL_RETRY_DELAY = Duration.ofMillis(500);
  static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);
  static final Duration STALLED_WRITE_THRESHOLD = Duration.ofMinutes(1);
  static final Duration OUTAGE_WARN_INTERVAL = Duration.ofMinutes(10);

  private static final Logger LOG = LoggerFactory.getLogger(BackupMetadataSyncer.class);

  private final int partitionId;
  private final BackupStore backupStore;
  private final BackupMetadataSyncerMetrics metrics;
  private final HistorySupplier historySupplier;
  private final ConcurrencyControl concurrencyControl;
  private final InstantSource clock;
  private final Duration stalledWriteThreshold;
  private final Duration outageWarnInterval;
  private final OutageBackoff backoff = new OutageBackoff(INITIAL_RETRY_DELAY, MAX_RETRY_DELAY);
  private final Object submissionLock = new Object();

  /**
   * Callers of {@link #store} and {@link #storeLatest} whose job has not run on the actor yet,
   * guarded by {@link #submissionLock}: a closing actor drops queued jobs without running them, so
   * {@link #close()} fails them instead.
   */
  private final Set<CompletableFuture<BackupMetadataSnapshot>> submittedWaiters = new HashSet<>();

  // Confined to concurrencyControl.
  private @Nullable BackupMetadataSnapshot latest;
  private @Nullable Payload pending;
  private @Nullable Payload writing;
  private @Nullable ScheduledTimer retryTimer;
  private @Nullable ScheduledTimer stallTimer;
  private Instant writeStartedAt = Instant.EPOCH;
  private Instant outageStartedAt = Instant.EPOCH;
  private Instant outageWarnedAt = Instant.EPOCH;

  /**
   * Identifies the current {@link #retryTimer}: cancelling a timer that already fired does not drop
   * its queued callback, so a callback of an earlier generation must do nothing.
   */
  private long retryTimerGeneration;

  private boolean behind;

  /** Whether the write in flight has not completed within {@link #stalledWriteThreshold}. */
  private boolean stalled;

  /**
   * Set on the actor by {@link #close()}, and guarded by {@link #submissionLock} with {@link
   * #submittedWaiters}, so that a caller arriving from another thread sees it.
   */
  private boolean closed;

  public BackupMetadataSyncer(
      final int partitionId,
      final BackupStore backupStore,
      final MeterRegistry meterRegistry,
      final HistorySupplier historySupplier,
      final ConcurrencyControl concurrencyControl) {
    this(
        partitionId,
        backupStore,
        meterRegistry,
        historySupplier,
        concurrencyControl,
        InstantSource.system(),
        STALLED_WRITE_THRESHOLD,
        OUTAGE_WARN_INTERVAL);
  }

  BackupMetadataSyncer(
      final int partitionId,
      final BackupStore backupStore,
      final MeterRegistry meterRegistry,
      final HistorySupplier historySupplier,
      final ConcurrencyControl concurrencyControl,
      final InstantSource clock,
      final Duration stalledWriteThreshold,
      final Duration outageWarnInterval) {
    this.partitionId = partitionId;
    this.backupStore = Objects.requireNonNull(backupStore, "backupStore");
    metrics = new BackupMetadataSyncerMetrics(meterRegistry);
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.concurrencyControl = Objects.requireNonNull(concurrencyControl, "concurrencyControl");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.stalledWriteThreshold =
        Objects.requireNonNull(stalledWriteThreshold, "stalledWriteThreshold");
    this.outageWarnInterval = Objects.requireNonNull(outageWarnInterval, "outageWarnInterval");
  }

  /**
   * Queues {@code snapshot} to be written, or the newest snapshot received if that is newer.
   *
   * @return a future that settles with the first write covering the snapshot written
   */
  public CompletableFuture<BackupMetadataSnapshot> store(final BackupMetadataSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    final var stored = new CompletableFuture<BackupMetadataSnapshot>();
    submit(
        stored,
        () -> {
          accept(snapshot);
          enqueue(Objects.requireNonNull(latest), stored);
        });
    return stored;
  }

  /**
   * Queues {@code snapshot} to be written like {@link #store}, without a caller to settle, so
   * callers that do not wait for the write, such as post-commit tasks, leave nothing behind while
   * writes stall.
   */
  public void storeInBackground(final BackupMetadataSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    concurrencyControl.run(
        () -> {
          accept(snapshot);
          enqueue(Objects.requireNonNull(latest), null);
        });
  }

  /** Keeps {@code snapshot} as the newest one received, if it is, without writing it. */
  public void record(final BackupMetadataSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    concurrencyControl.run(() -> accept(snapshot));
  }

  /**
   * Queues the newest snapshot received to be written again, at once if a failed write is backing
   * off, so a caller waiting for it, such as a manual sync request, does not wait for the backoff.
   * The backoff delay is kept, so a further failure backs off longer.
   *
   * @return a future that settles with the first write covering it, or fails if none was received
   */
  public CompletableFuture<BackupMetadataSnapshot> storeLatest() {
    final var stored = new CompletableFuture<BackupMetadataSnapshot>();
    submit(
        stored,
        () -> {
          if (latest == null) {
            stored.completeExceptionally(
                new IllegalStateException(
                    "Expected backup metadata of partition %d to sync, but the stream processor has not recorded any yet"
                        .formatted(partitionId)));
          } else {
            enqueue(latest, stored);
            retryNowIfBackingOff();
          }
        });
    return stored;
  }

  /**
   * Loads and parses the backup metadata of the given partition, parsing on {@code executor}.
   *
   * @return the metadata, or empty if none exists or it cannot be read
   */
  public static CompletableFuture<Optional<BackupMetadata>> load(
      final BackupStore backupStore, final int partitionId, final Executor executor) {
    return backupStore
        .loadBackupMetadata(partitionId)
        .handleAsync(
            (optBytes, error) -> {
              if (error != null) {
                LOG.warn("Failed to load backup metadata", error);
                return Optional.empty();
              }
              return optBytes.flatMap(BackupMetadataSyncer::parse);
            },
            executor);
  }

  /**
   * Stops retrying and fails every caller still waiting for a write, including callers whose job
   * has not run on the actor yet. A store write already in flight is not awaited and may still land
   * afterwards. Call on the actor.
   */
  @Override
  public void close() {
    final List<CompletableFuture<BackupMetadataSnapshot>> submitted;
    synchronized (submissionLock) {
      closed = true;
      submitted = List.copyOf(submittedWaiters);
      submittedWaiters.clear();
    }
    cancelRetryTimer();
    cancelStallTimer();
    final var error = closedException();
    submitted.forEach(waiter -> waiter.completeExceptionally(error));
    failWaiters(writing, error);
    failWaiters(pending, error);
    writing = null;
    pending = null;
    metrics.close();
  }

  /**
   * Runs {@code action} on the actor for the caller of {@code stored}, from any thread, including
   * the actor's: if the syncer closes before the job runs, {@code stored} fails instead.
   */
  private void submit(
      final CompletableFuture<BackupMetadataSnapshot> stored, final Runnable action) {
    final boolean submitted;
    synchronized (submissionLock) {
      submitted = !closed && submittedWaiters.add(stored);
    }
    if (!submitted) {
      stored.completeExceptionally(closedException());
      return;
    }
    try {
      concurrencyControl.run(
          () -> {
            if (claimSubmitted(stored)) {
              action.run();
            }
          });
    } catch (final RuntimeException e) {
      // a job that ran inline claimed the caller, so only a job that was never queued fails it
      if (!claimSubmitted(stored)) {
        throw e;
      }
      stored.completeExceptionally(e);
    }
  }

  /** Whether the caller of {@code stored} is still to be handled here, rather than by close. */
  private boolean claimSubmitted(final CompletableFuture<BackupMetadataSnapshot> stored) {
    synchronized (submissionLock) {
      return !closed && submittedWaiters.remove(stored);
    }
  }

  private static IllegalStateException closedException() {
    return new IllegalStateException("BackupMetadataSyncer is closed");
  }

  private static void failWaiters(final @Nullable Payload payload, final Throwable error) {
    if (payload != null) {
      payload.waiters().forEach(waiter -> waiter.completeExceptionally(error));
    }
  }

  private void accept(final BackupMetadataSnapshot snapshot) {
    if (latest == null || snapshot.revision() >= latest.revision()) {
      latest = snapshot;
    } else {
      LOG.debug(
          "Ignoring backup metadata revision {} of partition {}, older than revision {}",
          snapshot.revision(),
          partitionId,
          latest.revision());
    }
  }

  private void enqueue(
      final BackupMetadataSnapshot snapshot,
      final @Nullable CompletableFuture<BackupMetadataSnapshot> waiter) {
    if (closed) {
      if (waiter != null) {
        waiter.completeExceptionally(closedException());
      }
      return;
    }
    // A payload that never started writing hands its callers over to the newer one replacing it.
    final List<CompletableFuture<BackupMetadataSnapshot>> waiters =
        pending != null ? pending.waiters() : new ArrayList<>();
    if (waiter != null) {
      waiters.add(waiter);
    }
    pending = new Payload(snapshot, waiters);
    if (writing == null && retryTimer == null) {
      writeNext();
    }
  }

  private void retryNowIfBackingOff() {
    if (retryTimer != null && writing == null && pending != null) {
      cancelRetryTimer();
      writeNext();
    }
  }

  private void cancelRetryTimer() {
    retryTimerGeneration++;
    if (retryTimer != null) {
      retryTimer.cancel();
      retryTimer = null;
    }
  }

  private void cancelStallTimer() {
    stalled = false;
    if (stallTimer != null) {
      stallTimer.cancel();
      stallTimer = null;
    }
  }

  private void reportBehind() {
    metrics.setBehind(partitionId, behind || stalled);
  }

  private void writeNext() {
    final var queued = Objects.requireNonNull(pending);
    // a snapshot recorded after the pending one was queued, such as during a backoff, is newer
    final var payload = new Payload(Objects.requireNonNull(latest), queued.waiters());
    pending = null;
    final byte[] content;
    try {
      content = serialize(payload.snapshot());
    } catch (final JsonProcessingException | RuntimeException e) {
      // like a failed write: the callers fail at once, and the newest snapshot is retried
      onWriteFailed(payload, e);
      return;
    }
    writing = payload;
    writeStartedAt = clock.instant();
    stallTimer = concurrencyControl.schedule(stalledWriteThreshold, () -> onWriteStalled(payload));
    final CloseableSilently timer = metrics.startSyncTimer(partitionId);
    CompletableFuture<Void> written;
    try {
      written = backupStore.storeBackupMetadata(partitionId, content);
    } catch (final RuntimeException e) {
      written = CompletableFuture.failedFuture(e);
    }
    written.whenCompleteAsync(
        (ignored, error) -> {
          timer.close();
          onWriteCompleted(payload, content.length, error);
        },
        concurrencyControl);
  }

  private byte[] serialize(final BackupMetadataSnapshot snapshot) throws JsonProcessingException {
    return MAPPER.writeValueAsBytes(
        createMetadata(partitionId, snapshot.checkpoints(), snapshot.ranges(), historySupplier));
  }

  /** Runs once per write; a write that completed meanwhile is no longer {@link #writing}. */
  private void onWriteStalled(final Payload payload) {
    if (closed || stalled || writing != payload) {
      return;
    }
    stallTimer = null;
    stalled = true;
    reportBehind();
    LOG.warn(
        "Writing backup metadata of partition {} has not completed after {}; later writes wait for it",
        partitionId,
        Duration.between(writeStartedAt, clock.instant()));
  }

  private void onWriteCompleted(
      final Payload payload, final int contentLength, final @Nullable Throwable error) {
    if (closed || writing != payload) {
      return;
    }
    writing = null;
    cancelStallTimer();
    if (error == null) {
      onWriteSucceeded(payload, contentLength);
    } else {
      onWriteFailed(payload, error);
    }
  }

  private void onWriteSucceeded(final Payload payload, final int contentLength) {
    metrics.recordSuccessfulSync(partitionId, contentLength);
    if (backoff.onSuccess().recovered()) {
      LOG.info("Recovered writing backup metadata of partition {}", partitionId);
    }
    payload.waiters().forEach(waiter -> waiter.complete(payload.snapshot()));
    final var newest = Objects.requireNonNull(latest);
    if (pending == null && behind && newest.revision() > payload.snapshot().revision()) {
      // recorded while catching up, so the stored metadata is still behind until it is written
      pending = new Payload(newest, new ArrayList<>());
    }
    if (pending != null) {
      writeNext();
    } else {
      behind = false;
    }
    reportBehind();
  }

  private void onWriteFailed(final Payload payload, final Throwable error) {
    metrics.recordFailedSync(partitionId);
    behind = true;
    reportBehind();
    final var outcome = backoff.onFailure();
    final var now = clock.instant();
    if (outcome.outageStarted()) {
      outageStartedAt = now;
      outageWarnedAt = now;
      LOG.warn(
          "Failed to write backup metadata of partition {}, retrying in {}",
          partitionId,
          outcome.retryDelay(),
          error);
    } else if (Duration.between(outageWarnedAt, now).compareTo(outageWarnInterval) >= 0) {
      outageWarnedAt = now;
      LOG.warn(
          "Still failing to write backup metadata of partition {} after {} ({} consecutive failures), retrying in {}",
          partitionId,
          Duration.between(outageStartedAt, now),
          outcome.consecutiveFailures(),
          outcome.retryDelay(),
          error);
    } else {
      LOG.debug(
          "Failed to write backup metadata of partition {} ({} consecutive failures)",
          partitionId,
          outcome.consecutiveFailures(),
          error);
    }
    payload.waiters().forEach(waiter -> waiter.completeExceptionally(error));
    if (pending != null && !pending.waiters().isEmpty()) {
      // callers queued behind the failed write, such as a manual sync, get their own attempt now
      writeNext();
      return;
    }
    if (pending == null) {
      pending = new Payload(payload.snapshot(), new ArrayList<>());
    }
    final long generation = ++retryTimerGeneration;
    retryTimer = concurrencyControl.schedule(outcome.retryDelay(), () -> retry(generation));
  }

  private void retry(final long generation) {
    if (generation != retryTimerGeneration || writing != null) {
      return;
    }
    retryTimer = null;
    if (!closed && pending != null) {
      writeNext();
    }
  }

  private static Optional<BackupMetadata> parse(final byte[] bytes) {
    try {
      // a stored JSON null parses to null, which counts as no metadata like unparsable content
      return Optional.ofNullable(MAPPER.readValue(bytes, BackupMetadata.class));
    } catch (final IOException e) {
      LOG.warn("Failed to parse backup metadata", e);
      return Optional.empty();
    }
  }

  private static @NonNull BackupMetadata createMetadata(
      final int partitionId,
      @NonNull final SequencedCollection<Checkpoint> checkpoints,
      @NonNull final SequencedCollection<BackupRange> ranges,
      final HistorySupplier historySupplier) {
    final Optional<HistoryInfo> history = historySupplier.current();
    return new BackupMetadata(
        BackupMetadata.VERSION,
        partitionId,
        Instant.now(),
        checkpoints.stream()
            .map(
                entry ->
                    new BackupMetadata.CheckpointEntry(
                        entry.checkpointId(),
                        entry.checkpointPosition(),
                        Instant.ofEpochMilli(entry.checkpointTimestamp()),
                        entry.checkpointType(),
                        entry.firstLogPosition() > 0
                            ? OptionalLong.of(entry.firstLogPosition())
                            : OptionalLong.empty(),
                        entry.contiguous() ? Optional.of(true) : Optional.empty(),
                        entry.numberOfPartitions() > 0
                            ? OptionalInt.of(entry.numberOfPartitions())
                            : OptionalInt.empty()))
            .toList(),
        ranges.stream().map(range -> new RangeEntry(range.start(), range.end())).toList(),
        history.map(HistoryInfo::clusterId),
        history.map(HistoryInfo::tenantId));
  }

  /** A snapshot to write and the callers whose state it covers. */
  private record Payload(
      BackupMetadataSnapshot snapshot, List<CompletableFuture<BackupMetadataSnapshot>> waiters) {}
}
