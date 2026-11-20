/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms;

import io.camunda.db.rdbms.RdbmsSchemaManager;
import io.camunda.db.rdbms.exception.ExporterPositionMismatchException;
import io.camunda.db.rdbms.write.RdbmsWriterMetrics.FlushTrigger;
import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.db.rdbms.write.domain.ExporterPositionModel;
import io.camunda.db.rdbms.write.service.HistoryCleanupService;
import io.camunda.db.rdbms.write.service.HistoryDeletionService;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.exporter.api.context.ScheduledTask;
import io.camunda.zeebe.exporter.common.utils.RecordSizes;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.util.VisibleForTesting;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** https://docs.camunda.io/docs/next/components/zeebe/technical-concepts/process-lifecycles/ */
public final class RdbmsExporter {

  private static final Logger LOG = LoggerFactory.getLogger(RdbmsExporter.class);

  private final Map<ValueType, List<RdbmsExportHandler>> registeredHandlers;
  private Controller controller;

  private final int partitionId;
  private final RdbmsWriters rdbmsWriters;
  private final RdbmsSchemaManager rdbmsSchemaManager;

  // services
  private final HistoryCleanupService historyCleanupService;
  private final HistoryDeletionService historyDeletionService;

  // configuration
  private final Duration flushInterval;
  private final int queueSize;

  // volatile runtime properties
  private ExporterPositionModel exporterRdbmsPosition;
  private long lastPosition = -1;
  // record and handler that failed last; a redelivery of that record resumes at the failed handler
  private long failedPosition = -1;
  private int failedHandlerIndex;
  private long lastFlushedPosition = -1;
  private ScheduledTask currentFlushTask = null;
  private ScheduledTask currentCleanupTask = null;
  private ScheduledTask currentUsageMetricsCleanupTask = null;
  private ScheduledTask currentJobBatchMetricsCleanupTask = null;
  private ScheduledTask currentHistoryDeletionTask = null;

  // Track the oldest record timestamp in the current batch for exporting latency calculation
  private long oldestRecordTimestampInBatch = -1;

  private final LongSupplier nanoClock;

  private RdbmsExporter(
      final int partitionId,
      final Duration flushInterval,
      final int queueSize,
      final RdbmsWriters rdbmsWriters,
      final Map<ValueType, List<RdbmsExportHandler>> handlers,
      final RdbmsSchemaManager rdbmsSchemaManager,
      final HistoryCleanupService historyCleanupService,
      final HistoryDeletionService historyDeletionService,
      final LongSupplier nanoClock) {
    this.historyCleanupService = historyCleanupService;
    this.nanoClock = nanoClock;
    this.rdbmsWriters = rdbmsWriters;
    registeredHandlers = handlers;

    this.partitionId = partitionId;
    this.flushInterval = flushInterval;
    this.queueSize = queueSize;
    this.rdbmsSchemaManager = rdbmsSchemaManager;
    this.historyDeletionService = historyDeletionService;

    LOG.info(
        "[RDBMS Exporter P{}] RdbmsExporter created with Configuration: flushInterval={}, queueSize={}",
        partitionId,
        flushInterval,
        queueSize);
  }

  public void open(final Controller controller) {
    final long receivedPosition = lastPosition;
    try {
      doOpen(controller);
    } catch (final RuntimeException e) {
      // keep the received records for the next attempt, which must still replay them
      lastPosition = Math.max(lastPosition, receivedPosition);
      throw e;
    }
  }

  private void doOpen(final Controller controller) {
    this.controller = controller;
    rdbmsWriters.getExecutionQueue().reset();
    failedPosition = -1;
    LOG.info(
        "[RDBMS Exporter P{}] Opening exporter with broker position {}, last flushed position {}",
        partitionId,
        controller.getLastExportedRecordPosition(),
        lastFlushedPosition);

    if (!rdbmsSchemaManager.isInitialized()) {
      LOG.warn("[RDBMS Exporter P{}] Schema is not yet ready for use", partitionId);
      throw new ExporterException("Schema is not ready for use");
    }

    initializeRdbmsPosition();
    // On an in-process reopen, the records up to here were already handed to this instance; any
    // that were not flushed are dropped with the queue, so they must be replayed.
    final long receivedPosition = lastPosition;
    // Use whichever of the broker-acked position and this instance's own last-flushed position
    // (preserved across a close+reopen on the same instance) is more advanced. On a cold start
    // lastFlushedPosition is still -1, so this is exactly the broker position, matching what a
    // fresh restart would use. On an in-process reopen, this instance may have already flushed
    // further than what's been acknowledged to the broker.
    lastPosition = Math.max(controller.getLastExportedRecordPosition(), lastFlushedPosition);
    if (exporterRdbmsPosition.lastExportedPosition() > -1) {
      if (lastPosition < exporterRdbmsPosition.lastExportedPosition()) {
        // This is needed since the brokers last exported position is from its last snapshot and can
        // be different from ours.
        LOG.info(
            "[RDBMS Exporter P{}] Updating broker position {} to last exported position in rdbms {}",
            partitionId,
            lastPosition,
            exporterRdbmsPosition.lastExportedPosition());
        lastPosition = exporterRdbmsPosition.lastExportedPosition();
        updatePositionInBroker();
      }
      final long expectedPosition = Math.max(lastPosition, receivedPosition);
      if (expectedPosition > exporterRdbmsPosition.lastExportedPosition()) {
        LOG.info(
            "[RDBMS Exporter P{}] Broker position {} is more advanced than rdbms position {}. Requesting replay from {}",
            partitionId,
            expectedPosition,
            exporterRdbmsPosition.lastExportedPosition(),
            exporterRdbmsPosition.lastExportedPosition());
        lastPosition = exporterRdbmsPosition.lastExportedPosition();
        final boolean replayInitiated =
            controller.requestReplay(exporterRdbmsPosition.lastExportedPosition());
        if (!replayInitiated) {
          throw new ExporterException(
              String.format(
                  "[RDBMS Exporter P%d] Cannot replay records from position %d: log segments are no longer available. "
                      + "The RDBMS secondary storage cannot be recovered automatically.",
                  partitionId, exporterRdbmsPosition.lastExportedPosition() + 1));
        }
      }
    }
    lastFlushedPosition = lastPosition;

    rdbmsWriters
        .getExporterPositionService()
        .registerLockPositionHook(partitionId, () -> lastFlushedPosition);

    rdbmsWriters.getExecutionQueue().registerPreFlushListener(this::updatePositionInRdbms);
    rdbmsWriters.getExecutionQueue().registerPostFlushListener(this::updatePositionInBroker);
    rdbmsWriters.getExecutionQueue().registerPostFlushListener(this::recordExportingLatency);

    if (!flushAfterEachRecord()) {
      currentFlushTask =
          controller.scheduleCancellableTask(flushInterval, this::flushAndReschedule);
    }
    // schedule first cleanup in 1 second. Future intervals are given by the history cleanup service
    // itself
    currentCleanupTask =
        controller.scheduleCancellableTask(Duration.ofSeconds(1), this::cleanupHistory);
    currentUsageMetricsCleanupTask =
        controller.scheduleCancellableTask(Duration.ofSeconds(1), this::cleanupUsageMetricsHistory);
    currentJobBatchMetricsCleanupTask =
        controller.scheduleCancellableTask(
            Duration.ofSeconds(1), this::cleanupJobBatchMetricsHistory);
    currentHistoryDeletionTask =
        controller.scheduleCancellableTask(Duration.ofSeconds(1), this::deleteHistory);

    LOG.info(
        "[RDBMS Exporter P{}] Exporter opened with last exported position {}",
        partitionId,
        lastPosition);
  }

  public void close() {
    try {
      if (currentFlushTask != null) {
        currentFlushTask.cancel();
      }
      if (currentCleanupTask != null) {
        currentCleanupTask.cancel();
      }
      if (currentUsageMetricsCleanupTask != null) {
        currentUsageMetricsCleanupTask.cancel();
      }
      if (currentJobBatchMetricsCleanupTask != null) {
        currentJobBatchMetricsCleanupTask.cancel();
      }
      if (currentHistoryDeletionTask != null) {
        currentHistoryDeletionTask.cancel();
      }

      try {
        rdbmsWriters.flush(true);
      } catch (final Exception e) {
        LOG.warn(
            "[RDBMS Exporter P{}] Failed to execute final flush on close for partition {}",
            partitionId,
            partitionId);
        throw e;
      }

      rdbmsWriters.getExecutionQueue().reset();
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to flush records before closing exporter.", partitionId, e);
    }

    LOG.info(
        "[RDBMS Exporter P{}] Exporter closed at positions Broker {}, RDBMS {}",
        partitionId,
        lastPosition,
        exporterRdbmsPosition == null ? null : exporterRdbmsPosition.lastExportedPosition());
  }

  public void export(final Record<?> record) {
    final long exportStartNanos = nanoClock.getAsLong();

    LOG.trace(
        "[RDBMS Exporter P{}] Process record {}-{} - {}:{}",
        partitionId,
        record.getPartitionId(),
        record.getPosition(),
        record.getValueType(),
        record.getIntent());

    // this may be a retry - do not re-process the record but still trigger a flush
    // when it is not a retry but a re-delivery because of other reasons (exporter guarantees
    // at-least-once), the queue will be empty and flush will be a no-op.
    final boolean alreadyProcessed = record.getPosition() <= lastPosition;

    boolean exported = false;
    boolean shouldFlushAfterRecordProcessed = false;
    if (!alreadyProcessed && registeredHandlers.containsKey(record.getValueType())) {
      // when a handler throws, the broker redelivers the record. Handlers that already completed
      // have queued their statements, so resume at the handler that failed instead of queueing them
      // a second time. Queued items cannot be rolled back as merges mutate already queued items.
      final int resumeAt = record.getPosition() == failedPosition ? failedHandlerIndex : 0;
      final var handlers = registeredHandlers.get(record.getValueType());
      for (int i = 0; i < handlers.size(); i++) {
        final var handler = handlers.get(i);
        try {
          if (!handler.canExport(record)) {
            LOG.trace(
                "[RDBMS Exporter P{}] Handler {} can not export record {}",
                partitionId,
                handler.getClass(),
                record.getValueType());
            continue;
          }
          if (i >= resumeAt) {
            LOG.trace(
                "[RDBMS Exporter P{}] Exporting record {} with handler {}",
                partitionId,
                record.getValue(),
                handler.getClass());
            handler.export(record);
          }
        } catch (final Exception e) {
          // canExport of an already completed handler can fail again; never resume before it
          failedPosition = record.getPosition();
          failedHandlerIndex = Math.max(i, resumeAt);
          throw e;
        }
        exported = true;
        shouldFlushAfterRecordProcessed |= handler.shouldFlushAfterRecordProcessed();
      }
    } else if (!alreadyProcessed) {
      LOG.trace(
          "[RDBMS Exporter P{}] No registered handler found for {}",
          partitionId,
          record.getValueType());
    }

    if (!alreadyProcessed) {
      lastPosition = record.getPosition();
      failedPosition = -1;
    }

    if (exported || alreadyProcessed) {
      if (exported) {
        // Track the oldest record timestamp in the current batch
        final long recordTimestamp = record.getTimestamp();
        if (oldestRecordTimestampInBatch < 0 || recordTimestamp < oldestRecordTimestampInBatch) {
          oldestRecordTimestampInBatch = recordTimestamp;
        }
        rdbmsWriters.getExecutionQueue().addEstimatedBytes(RecordSizes.of(record));
      }
      // causes a flush check after each processed record. Depending on the queue size and
      // configuration, the writers ExecutionQueue may or may not flush here. When retrying an
      // already-processed record we force the flush so the queue that failed to flush before is
      // drained instead of lingering.
      try {
        final boolean shouldFlush =
            alreadyProcessed || flushAfterEachRecord() || shouldFlushAfterRecordProcessed;
        final boolean flushed = rdbmsWriters.flush(shouldFlush);
        if (flushed) {
          resetIntervalFlush(exportStartNanos);
        }
      } catch (final ExporterPositionMismatchException e) {
        throw reopenOnPositionMismatch(e);
      } catch (final Exception e) {
        LOG.warn(
            "[RDBMS Exporter P{}] Failed to flush record for positions {} to {} to the database.",
            partitionId,
            lastFlushedPosition + 1,
            lastPosition);
        throw e;
      }
    } else {
      LOG.trace(
          "[RDBMS Exporter P{}] Record with key {} and original partitionId {} could not be exported {}.",
          partitionId,
          record.getKey(),
          Protocol.decodePartitionId(record.getKey()),
          record);
    }
  }

  /**
   * After a flush triggered not by an interval, we need to reset the interval flush task to avoid
   * too many flushes.
   */
  private void resetIntervalFlush(final long workStartNanos) {
    if (!flushAfterEachRecord() && currentFlushTask != null) {
      currentFlushTask.cancel();
      scheduleIntervalFlush(workStartNanos);
    }
  }

  /**
   * Schedules the next interval flush {@code flushInterval} after the work that started at {@code
   * workStartNanos} (an export or interval flush, including the flush itself) completed.
   *
   * <p>The actor clock is only refreshed between actor jobs, so a delay passed to the controller at
   * the end of a flush counts from when the current job started, not from now. When a flush blocks
   * for longer than {@code flushInterval} (e.g. against a high-latency database) the next flush
   * would already be due and run right away, leaving the exporter alternating between a flush and a
   * single exported record. Adding the time spent in this job to the delay compensates for that.
   */
  private void scheduleIntervalFlush(final long workStartNanos) {
    final Duration workDuration = Duration.ofNanos(nanoClock.getAsLong() - workStartNanos);
    currentFlushTask =
        controller.scheduleCancellableTask(
            flushInterval.plus(workDuration), this::flushAndReschedule);
  }

  public void purge() {
    if (currentFlushTask != null) {
      currentFlushTask.cancel();
    }
    if (currentCleanupTask != null) {
      currentCleanupTask.cancel();
    }
    if (currentUsageMetricsCleanupTask != null) {
      currentUsageMetricsCleanupTask.cancel();
    }
    if (currentJobBatchMetricsCleanupTask != null) {
      currentJobBatchMetricsCleanupTask.cancel();
    }
    if (currentHistoryDeletionTask != null) {
      currentHistoryDeletionTask.cancel();
    }

    rdbmsWriters.getRdbmsPurger().purgeRdbms();
  }

  private void updatePositionInBroker() {
    LOG.trace("[RDBMS Exporter P{}] Updating position to {} in broker", partitionId, lastPosition);
    lastFlushedPosition = lastPosition;
    controller.updateLastExportedRecordPosition(lastPosition);
  }

  private void updatePositionInRdbms() {
    if (lastPosition > exporterRdbmsPosition.lastExportedPosition()) {
      LOG.trace("[RDBMS Exporter P{}] Updating position to {} in rdbms", partitionId, lastPosition);
      exporterRdbmsPosition =
          new ExporterPositionModel(
              exporterRdbmsPosition.partitionId(),
              exporterRdbmsPosition.exporter(),
              lastPosition,
              exporterRdbmsPosition.created(),
              LocalDateTime.now());
      rdbmsWriters.getExporterPositionService().update(exporterRdbmsPosition);
    }
  }

  private void recordExportingLatency() {
    if (oldestRecordTimestampInBatch >= 0) {
      final long latencyMs = System.currentTimeMillis() - oldestRecordTimestampInBatch;
      rdbmsWriters.getMetrics().recordExportingLatency(latencyMs);
      // Reset for the next batch
      oldestRecordTimestampInBatch = -1;
    }
  }

  private void initializeRdbmsPosition() {
    try {
      exporterRdbmsPosition = rdbmsWriters.getExporterPositionService().findOne(partitionId);
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to initialize exporter position because Database is not ready, retrying ... {}",
          partitionId,
          e.getMessage());
      throw e;
    }

    if (exporterRdbmsPosition == null) {
      exporterRdbmsPosition =
          new ExporterPositionModel(
              partitionId,
              getClass().getSimpleName(),
              lastPosition,
              LocalDateTime.now(),
              LocalDateTime.now());
      rdbmsWriters.getExporterPositionService().createWithoutQueue(exporterRdbmsPosition);
      LOG.debug("[RDBMS Exporter P{}] Initialize position in rdbms", partitionId);
    } else {
      LOG.debug(
          "[RDBMS Exporter P{}] Found position in rdbms for this exporter: {}",
          partitionId,
          exporterRdbmsPosition);
    }
  }

  private boolean flushAfterEachRecord() {
    return flushInterval.isZero() || queueSize <= 0;
  }

  @VisibleForTesting
  void flushAndReschedule() {
    final long workStartNanos = nanoClock.getAsLong();
    try {
      flushExecutionQueue();
    } catch (final ExporterPositionMismatchException e) {
      throw reopenOnPositionMismatch(e);
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to flush records for positions {} to {} to the database",
          partitionId,
          lastFlushedPosition + 1,
          lastPosition);
    } finally {
      scheduleIntervalFlush(workStartNanos);
    }
  }

  private ExporterException reopenOnPositionMismatch(final ExporterPositionMismatchException e) {
    LOG.warn(
        "[RDBMS Exporter P{}] Exporter position conflict detected during flush — requesting reopen to re-sync from DB position.",
        partitionId);
    return new ExporterException(
        String.format(
            "[RDBMS Exporter P%d] Flush failed due to exporter position conflict;"
                + " exporter will reopen to re-sync.",
            partitionId),
        e,
        ExporterException.Compensation.REOPEN);
  }

  @VisibleForTesting
  void cleanupHistory() {
    try {
      final var newDuration =
          historyCleanupService.cleanupHistory(partitionId, OffsetDateTime.now());
      currentCleanupTask = controller.scheduleCancellableTask(newDuration, this::cleanupHistory);
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to cleanup history, retrying ... {}",
          partitionId,
          e.getMessage());
      currentCleanupTask =
          controller.scheduleCancellableTask(
              historyCleanupService.getCurrentCleanupInterval(partitionId), this::cleanupHistory);
    }
  }

  @VisibleForTesting
  void cleanupUsageMetricsHistory() {

    try {
      historyCleanupService.cleanupUsageMetricsHistory(partitionId, OffsetDateTime.now());
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to cleanup usage metrics history, retrying ... {}",
          partitionId,
          e.getMessage());
    }
    currentUsageMetricsCleanupTask =
        controller.scheduleCancellableTask(
            historyCleanupService.getUsageMetricsHistoryCleanupInterval(),
            this::cleanupUsageMetricsHistory);
  }

  @VisibleForTesting
  void cleanupJobBatchMetricsHistory() {
    try {
      historyCleanupService.cleanupJobBatchMetricsHistory(partitionId, OffsetDateTime.now());
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to cleanup job batch metrics history, retrying ... {}",
          partitionId,
          e.getMessage());
    }
    currentJobBatchMetricsCleanupTask =
        controller.scheduleCancellableTask(
            historyCleanupService.getJobBatchMetricsHistoryCleanupInterval(),
            this::cleanupJobBatchMetricsHistory);
  }

  @VisibleForTesting
  void deleteHistory() {
    try {
      final var newDuration = historyDeletionService.deleteHistory(partitionId);
      currentHistoryDeletionTask =
          controller.scheduleCancellableTask(newDuration, this::deleteHistory);
    } catch (final Exception e) {
      LOG.warn(
          "[RDBMS Exporter P{}] Failed to delete history, retrying ... {}",
          partitionId,
          e.getMessage());
      currentHistoryDeletionTask =
          controller.scheduleCancellableTask(
              historyDeletionService.getCurrentDelayBetweenRuns(), this::deleteHistory);
    }
  }

  @VisibleForTesting(
      "Each exporter creates it's own executionQueue, so we need an accessible flush method for tests")
  public void flushExecutionQueue() {
    if (flushAfterEachRecord()) {
      LOG.warn("Unnecessary flush called, since flush interval is zero or max queue size is zero");
      return;
    }
    rdbmsWriters.getMetrics().recordQueueFlush(FlushTrigger.FLUSH_INTERVAL);
    rdbmsWriters.flush(true);
  }

  @VisibleForTesting("Allows verification of registered handlers in tests")
  Map<ValueType, List<RdbmsExportHandler>> getRegisteredHandlers() {
    return registeredHandlers;
  }

  public static final class Builder {

    private int partitionId;
    private Duration flushInterval;
    private int queueSize;
    private RdbmsWriters rdbmsWriters;
    private RdbmsSchemaManager rdbmsSchemaManager;
    private Map<ValueType, List<RdbmsExportHandler>> handlers = new EnumMap<>(ValueType.class);
    private HistoryCleanupService historyCleanupService;
    private HistoryDeletionService historyDeletionService;
    private LongSupplier nanoClock = System::nanoTime;

    public Builder partitionId(final int value) {
      partitionId = value;
      return this;
    }

    public Builder flushInterval(final Duration value) {
      flushInterval = value;
      return this;
    }

    public Builder queueSize(final int value) {
      queueSize = value;
      return this;
    }

    public Builder rdbmsWriter(final RdbmsWriters value) {
      rdbmsWriters = value;
      return this;
    }

    public Builder handlers(final Map<ValueType, List<RdbmsExportHandler>> value) {
      handlers = value;
      return this;
    }

    public Builder rdbmsSchemaManager(final RdbmsSchemaManager value) {
      rdbmsSchemaManager = value;
      return this;
    }

    public Builder withHandler(final ValueType valueType, final RdbmsExportHandler handler) {
      if (!handlers.containsKey(valueType)) {
        handlers.put(valueType, new ArrayList<>());
      }
      handlers.get(valueType).add(handler);

      return this;
    }

    public Builder historyCleanupService(final HistoryCleanupService historyCleanupService) {
      this.historyCleanupService = historyCleanupService;
      return this;
    }

    public Builder historyDeletionService(final HistoryDeletionService historyDeletionService) {
      this.historyDeletionService = historyDeletionService;
      return this;
    }

    @VisibleForTesting("Allows controlling elapsed time for interval flush scheduling")
    Builder nanoClock(final LongSupplier nanoClock) {
      this.nanoClock = nanoClock;
      return this;
    }

    public RdbmsExporter build() {
      return new RdbmsExporter(
          partitionId,
          flushInterval,
          queueSize,
          rdbmsWriters,
          handlers,
          rdbmsSchemaManager,
          historyCleanupService,
          historyDeletionService,
          nanoClock);
    }
  }
}
