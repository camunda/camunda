/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SequencedCollection;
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
 * {@link #store} may be called from any thread: it serializes the given state immediately and hands
 * the bytes to the actor, which owns all upload state.
 *
 * <p>At most one write is in flight. A payload stored while a write is in flight or backing off
 * replaces the pending payload, so intermediate states are coalesced and payloads are written in
 * the order they were stored, never one after a payload stored later. Each future returned by
 * {@link #store} settles with the first write that covers its payload: it completes when that write
 * succeeds and fails as soon as that write fails. A failed write keeps its payload pending, unless
 * a newer payload replaced it, and retries with backoff until a write succeeds or the syncer is
 * closed. New payloads wait for a running backoff instead of resetting it.
 *
 * <pre>
 *          store            succeeded, nothing pending
 *   IDLE ──────────▶ WRITING ───────────────────────────▶ IDLE
 *                    │  ▲  └─ succeeded, newer payload pending ─▶ WRITING
 *             failed │  │ retry timer fired
 *                    ▼  │
 *                 BACKING OFF
 * </pre>
 *
 * <p>Ordering only holds within one instance. Stores overwrite the file unconditionally, so a write
 * a previous leader issued before stepping down may land after this leader's write; the file then
 * shows the previous leader's older state until this partition writes again. Step-down drains the
 * previous leader's in-flight writes (bounded by a timeout) and {@link #close()} stops its retries,
 * which keeps that window short, but does not close it.
 */
public final class BackupMetadataSyncer implements AutoCloseable {

  public static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new Jdk8Module())
          .registerModule(new JavaTimeModule())
          .disable(WRITE_DATES_AS_TIMESTAMPS);

  static final Duration INITIAL_RETRY_DELAY = Duration.ofMillis(500);
  static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);

  private static final Logger LOG = LoggerFactory.getLogger(BackupMetadataSyncer.class);

  private final int partitionId;
  private final BackupStore backupStore;
  private final BackupMetadataSyncerMetrics metrics;
  private final HistorySupplier historySupplier;
  private final ConcurrencyControl concurrencyControl;
  private final OutageBackoff backoff = new OutageBackoff(INITIAL_RETRY_DELAY, MAX_RETRY_DELAY);

  // Confined to concurrencyControl.
  private @Nullable Payload pending;
  private @Nullable Payload writing;
  private @Nullable ScheduledTimer retryTimer;
  private boolean closed;

  public BackupMetadataSyncer(
      final int partitionId,
      final BackupStore backupStore,
      final MeterRegistry meterRegistry,
      final HistorySupplier historySupplier,
      final ConcurrencyControl concurrencyControl) {
    this.partitionId = partitionId;
    this.backupStore = Objects.requireNonNull(backupStore, "backupStore");
    metrics = new BackupMetadataSyncerMetrics(meterRegistry);
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.concurrencyControl = Objects.requireNonNull(concurrencyControl, "concurrencyControl");
  }

  /**
   * Serializes the given checkpoints and ranges on the calling thread and queues them to be
   * written. The collections must not change afterwards.
   *
   * @return a future that settles with the first write covering this state
   */
  public CompletableFuture<Void> store(
      final SequencedCollection<Checkpoint> checkpoints,
      final SequencedCollection<BackupRange> ranges) {
    final byte[] content;
    try {
      content =
          MAPPER.writeValueAsBytes(
              createMetadata(partitionId, checkpoints, ranges, historySupplier));
    } catch (final JsonProcessingException e) {
      LOG.error("Failed to serialize backup metadata", e);
      return CompletableFuture.failedFuture(e);
    }
    final var stored = new CompletableFuture<Void>();
    concurrencyControl.run(() -> enqueue(content, stored));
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

  /** Stops retrying and fails every caller still waiting for a write. Call on the actor. */
  @Override
  public void close() {
    closed = true;
    if (retryTimer != null) {
      retryTimer.cancel();
      retryTimer = null;
    }
    final var error = new IllegalStateException("BackupMetadataSyncer is closed");
    failWaiters(writing, error);
    failWaiters(pending, error);
    writing = null;
    pending = null;
    metrics.close();
  }

  private static void failWaiters(final @Nullable Payload payload, final Throwable error) {
    if (payload != null) {
      payload.waiters().forEach(waiter -> waiter.completeExceptionally(error));
    }
  }

  private void enqueue(final byte[] content, final CompletableFuture<Void> waiter) {
    if (closed) {
      waiter.completeExceptionally(new IllegalStateException("BackupMetadataSyncer is closed"));
      return;
    }
    // A payload that never started writing hands its callers over to the newer one replacing it.
    final List<CompletableFuture<Void>> waiters =
        pending != null ? pending.waiters() : new ArrayList<>();
    waiters.add(waiter);
    pending = new Payload(content, waiters);
    if (writing == null && retryTimer == null) {
      writeNext();
    }
  }

  private void writeNext() {
    final var payload = Objects.requireNonNull(pending);
    pending = null;
    writing = payload;
    final CloseableSilently timer = metrics.startSyncTimer(partitionId);
    CompletableFuture<Void> written;
    try {
      written = backupStore.storeBackupMetadata(partitionId, payload.content());
    } catch (final RuntimeException e) {
      written = CompletableFuture.failedFuture(e);
    }
    written.whenCompleteAsync(
        (ignored, error) -> {
          timer.close();
          onWriteCompleted(payload, error);
        },
        concurrencyControl);
  }

  private void onWriteCompleted(final Payload payload, final @Nullable Throwable error) {
    if (closed || writing != payload) {
      return;
    }
    writing = null;
    if (error == null) {
      onWriteSucceeded(payload);
    } else {
      onWriteFailed(payload, error);
    }
  }

  private void onWriteSucceeded(final Payload payload) {
    metrics.recordSuccessfulSync(partitionId, payload.content().length);
    if (backoff.onSuccess().recovered()) {
      LOG.info("Recovered writing backup metadata of partition {}", partitionId);
    }
    payload.waiters().forEach(waiter -> waiter.complete(null));
    if (pending != null) {
      writeNext();
    } else {
      metrics.setBehind(partitionId, false);
    }
  }

  private void onWriteFailed(final Payload payload, final Throwable error) {
    metrics.recordFailedSync(partitionId);
    metrics.setBehind(partitionId, true);
    final var outcome = backoff.onFailure();
    if (outcome.outageStarted()) {
      LOG.warn(
          "Failed to write backup metadata of partition {}, retrying in {}",
          partitionId,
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
    if (pending == null) {
      pending = new Payload(payload.content(), new ArrayList<>());
    }
    retryTimer = concurrencyControl.schedule(outcome.retryDelay(), this::retry);
  }

  private void retry() {
    retryTimer = null;
    if (!closed && pending != null) {
      writeNext();
    }
  }

  private static Optional<BackupMetadata> parse(final byte[] bytes) {
    try {
      return Optional.of(MAPPER.readValue(bytes, BackupMetadata.class));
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
                        entry.contiguous() ? Optional.of(true) : Optional.empty()))
            .toList(),
        ranges.stream().map(range -> new RangeEntry(range.start(), range.end())).toList(),
        history.map(HistoryInfo::clusterId),
        history.map(HistoryInfo::tenantId));
  }

  /** Serialized metadata and the callers whose state it covers. */
  private record Payload(byte[] content, List<CompletableFuture<Void>> waiters) {}
}
