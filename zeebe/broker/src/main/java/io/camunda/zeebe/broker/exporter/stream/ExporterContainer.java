/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.exporter.stream;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.exporter.context.ExporterContext;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector.ExporterInitializationInfo;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.exporter.api.context.ScheduledExecutorFactory;
import io.camunda.zeebe.exporter.api.context.ScheduledTask;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.retry.BackOffRetryStrategy;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.jar.ThreadContextUtil;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Optional;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

@SuppressWarnings("java:S112") // allow generic exception when calling Exporter#configure
final class ExporterContainer implements Controller {

  private static final Logger LOG = Loggers.EXPORTER_LOGGER;
  private static final Duration MAX_REOPEN_BACKOFF = Duration.ofSeconds(10);

  private static final String SKIP_POSITION_UPDATE_ERROR_MESSAGE =
      "Failed to update exporter position when skipping filtered record, can be skipped, but may indicate an issue if it occurs often";

  private final PartitionId partitionId;
  private final String clusterId;
  private final String licenseKey;
  private final MeterRegistry meterRegistry;
  private final InstantSource clock;
  private final ScheduledExecutorFactory scheduledExecutorFactory;
  private ExporterContext context;
  private Exporter exporter;
  private long position;

  private ExporterPhase phase = ExporterPhase.EXPORTING;

  private long lastUnacknowledgedPosition;
  private long lastAcknowledgedPosition;
  private byte[] lastExportedMetadata;
  private ExportersState exportersState;
  private ExporterMetrics metrics;
  private ActorControl actor;
  private final ExporterInitializationInfo initializationInfo;
  private final ExporterReplayControl replayControl;
  private boolean replayAcceptedOnReopen;
  private boolean reopenPending;
  private boolean removed;
  private boolean closed;
  private TargetState targetState = TargetState.CONFIGURED;
  private @Nullable PendingRestart pendingRestart;
  private boolean closingForRestart;
  private boolean replayPending;
  private boolean retryingRestart;
  private long replays;
  private long closes;

  ExporterContainer(
      final ExporterDescriptor descriptor,
      final PartitionId partitionId,
      final String clusterId,
      final String licenseKey,
      final ExporterInitializationInfo initializationInfo,
      final MeterRegistry meterRegistry,
      final InstantSource clock,
      final ScheduledExecutorFactory scheduledExecutorFactory,
      final ExporterReplayControl replayControl) {
    this.initializationInfo = initializationInfo;
    this.replayControl = replayControl;
    this.partitionId = partitionId;
    this.clusterId = clusterId;
    this.licenseKey = licenseKey;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
    this.scheduledExecutorFactory = scheduledExecutorFactory;
    context = newContext(descriptor);
    exporter = descriptor.newInstance();
  }

  private ExporterContext newContext(final ExporterDescriptor descriptor) {
    return new ExporterContext(
        Loggers.getExporterLogger(descriptor.getId()),
        descriptor.getConfiguration(),
        partitionId,
        clusterId,
        licenseKey,
        meterRegistry,
        clock,
        scheduledExecutorFactory);
  }

  void initContainer(
      final ActorControl actor,
      final ExporterMetrics metrics,
      final ExportersState state,
      final ExporterPhase phase) {
    this.actor = actor;
    this.metrics = metrics;
    exportersState = state;
    this.phase = phase;
  }

  private void initPosition() {
    position = exportersState.getPosition(getId());
    lastUnacknowledgedPosition = position;
    lastAcknowledgedPosition = position;
    if (position == ExportersState.VALUE_NOT_FOUND) {
      exportersState.setPosition(getId(), -1L);
    }
  }

  private void initExporterState() {
    final var initializeFrom = initializationInfo.initializeFrom();
    if (initializeFrom != null) {
      final var metadata = exportersState.getExporterMetadata(initializeFrom);
      final var otherPosition = exportersState.getPosition(initializeFrom);
      exportersState.initializeExporterState(
          getId(), otherPosition, metadata, initializationInfo.metadataVersion());
    } else {
      // No need to initialize metadata, just set the version and initialize the position
      exportersState.initializeExporterState(
          getId(), -1L, null, initializationInfo.metadataVersion());
    }
  }

  void initMetadata() {
    final var curMetadata = exportersState.getMetadataVersion(getId());
    final var metadataVersion = initializationInfo.metadataVersion();

    if (metadataVersion > curMetadata) {
      initExporterState();
    }

    initPosition();
  }

  void openExporter() {
    if (pendingRestart == null) {
      openCurrentExporter();
    }
    targetState = TargetState.OPEN;
  }

  private void openCurrentExporter() {
    LOG.debug("Open exporter with id '{}'", getId());
    replayAcceptedOnReopen = false;
    ThreadContextUtil.runWithClassLoader(
        () -> exporter.open(this), exporter.getClass().getClassLoader());
  }

  public ExporterContext getContext() {
    return context;
  }

  public Exporter getExporter() {
    return exporter;
  }

  public long getPosition() {
    return position;
  }

  long getLastUnacknowledgedPosition() {
    return lastUnacknowledgedPosition;
  }

  /**
   * Updates the exporter's position if it is up-to-date - that is, if it's last acknowledged
   * position is greater than or equal to its last unacknowledged position. This is safe to do when
   * skipping records as it means we passed no record to this exporter between both.
   *
   * @param eventPosition the new, up-to-date position
   */
  void updatePositionOnSkipIfUpToDate(final long eventPosition) {
    if (pendingRestart != null) {
      // The replacement may accept records skipped by the current filter.
      replayPending |= position < eventPosition;
      return;
    }
    if (replayPending) {
      // keep the position: the pending replay starts from it
      return;
    }
    if (position >= lastUnacknowledgedPosition && position < eventPosition) {
      try {
        updateExporterState(eventPosition);
      } catch (final Exception e) {
        LOG.warn(SKIP_POSITION_UPDATE_ERROR_MESSAGE, e);
      }
    }
  }

  private void updateExporterState(final long eventPosition) {
    updateExporterState(eventPosition, null);
  }

  private void updateExporterState(final long eventPosition, final byte[] metadata) {
    // A removed exporter may still acknowledge a position while closing, e.g. when flushing, and
    // that update runs only after the director removed the exporter's state. Writing it would
    // re-add
    // a position that never advances again, and holds back compaction until the next restart.
    if (removed) {
      return;
    }

    if (position < eventPosition) {
      lastAcknowledgedPosition = eventPosition;
      lastExportedMetadata = metadata;
      if (phase == ExporterPhase.EXPORTING) {
        DirectBuffer metadataBuffer = null;
        if (metadata != null) {
          metadataBuffer = BufferUtil.wrapArray(metadata);
        }
        exportersState.setExporterState(getId(), eventPosition, metadataBuffer);
        metrics.setLastUpdatedExportedPosition(getId(), eventPosition);
        position = eventPosition;
      }
    }
  }

  @Override
  public void updateLastExportedRecordPosition(final long position) {
    actor.run(() -> updateExporterState(position));
  }

  @Override
  public void updateLastExportedRecordPosition(final long position, final byte[] metadata) {
    actor.run(() -> updateExporterState(position, metadata));
  }

  @Override
  public long getLastExportedRecordPosition() {
    return getPosition();
  }

  @Override
  public ScheduledTask scheduleCancellableTask(final Duration delay, final Runnable task) {
    final var closesWhenScheduled = closes;
    final var scheduledTimer =
        actor.schedule(
            delay,
            () -> {
              // skip tasks scheduled by an exporter instance that has since been closed
              if (closes == closesWhenScheduled) {
                runScheduledTask(task);
              }
            });
    return scheduledTimer::cancel;
  }

  /**
   * Runs a task the exporter scheduled through its controller. An {@link ExporterException} with
   * {@link ExporterException.Compensation#REOPEN} reopens the exporter, as it does when thrown from
   * {@link #exportRecord}, so that an exporter can also recover from a problem found outside of
   * exporting a record, e.g. in a periodic flush.
   */
  private void runScheduledTask(final Runnable task) {
    try {
      task.run();
    } catch (final ExporterException ex) {
      if (ex.getCompensation() != ExporterException.Compensation.REOPEN) {
        throw ex;
      }
      context
          .getLogger()
          .warn("Scheduled task of exporter '{}' requires reopen to re-sync position", getId(), ex);
      reopenPending = true;
      // an idle partition delivers no record that would retry a failed reopen
      new BackOffRetryStrategy(actor, MAX_REOPEN_BACKOFF)
          .runWithRetry(this::reopenIfPending, () -> removed);
    }
  }

  /**
   * Reopens the exporter if a reopen was requested and has not succeeded yet. Until it succeeds, no
   * record is delivered to the exporter.
   *
   * @return {@code false} if the reopen failed
   */
  private boolean reopenIfPending() {
    if (!reopenPending || removed || pendingRestart != null) {
      return true;
    }
    try {
      reopenExporter();
      reopenPending = false;
      return true;
    } catch (final Exception e) {
      context.getLogger().error("Failed to reopen exporter '{}'", getId(), e);
      return false;
    }
  }

  @Override
  public Optional<byte[]> readMetadata() {
    return Optional.ofNullable(exportersState.getExporterMetadata(getId()))
        .filter(metadata -> metadata.capacity() > 0)
        .map(BufferUtil::bufferAsArray);
  }

  @Override
  public boolean requestReplay(final long lastExportedPosition) {
    LOG.info(
        "Replay requested for exporter '{}': resetting position from {} to {}",
        getId(),
        position,
        lastExportedPosition);

    final boolean replayResult = replayControl.requestReplay(lastExportedPosition);
    if (replayResult) {
      position = lastExportedPosition;
      lastUnacknowledgedPosition = lastExportedPosition;
      lastAcknowledgedPosition = lastExportedPosition;
      lastExportedMetadata = null;
      exportersState.setPosition(getId(), lastExportedPosition);
      replayAcceptedOnReopen = true;
      replays++;
    }
    return replayResult;
  }

  public String getId() {
    return context.getConfiguration().getId();
  }

  private boolean acceptRecord(final RecordMetadata rawMetadata, final TypedRecord<?> typedEvent) {
    final Context.RecordFilter filter = context.getFilter();
    return filter.acceptType(rawMetadata.getRecordType())
        && filter.acceptValue(rawMetadata.getValueType())
        && filter.acceptIntent(rawMetadata.getIntent())
        && filter.acceptRecord(typedEvent);
  }

  void configureExporter() throws Exception {
    LOG.debug("Configure exporter with id '{}'", getId());
    ThreadContextUtil.runCheckedWithClassLoader(
        () -> exporter.configure(context), exporter.getClass().getClassLoader());
  }

  ExportOutcome exportRecord(final RecordMetadata rawMetadata, final TypedRecord<?> typedEvent) {
    if (pendingRestart != null) {
      final var replaysBefore = replays;
      if (!restartIfPending()) {
        return ExportOutcome.RETRY;
      }
      if (replays != replaysBefore) {
        // The reader rewound during restart. Let replay deliver this record in order.
        return ExportOutcome.ABORT_REPLAY;
      }
    }
    if (replayPending) {
      return replayIfPending() ? ExportOutcome.ABORT_REPLAY : ExportOutcome.RETRY;
    }
    if (reopenPending) {
      if (!reopenIfPending()) {
        return ExportOutcome.RETRY;
      }
      if (replayAcceptedOnReopen) {
        return ExportOutcome.ABORT_REPLAY;
      }
    }
    try {
      // A different exporter can rewind the shared reader while this one still has a batch
      // buffered.
      if (Math.max(position, lastUnacknowledgedPosition) < typedEvent.getPosition()) {
        if (acceptRecord(rawMetadata, typedEvent)) {
          export(typedEvent);
        } else {
          updatePositionOnSkipIfUpToDate(typedEvent.getPosition());
        }
      }
      return ExportOutcome.EXPORTED;
    } catch (final ExporterException ex) {
      if (ex.getCompensation() == ExporterException.Compensation.REOPEN) {
        context
            .getLogger()
            .warn(
                "Export error for exporter '{}' requires reopen to re-sync position", getId(), ex);
        reopenPending = true;
        if (reopenIfPending() && replayAcceptedOnReopen) {
          context
              .getLogger()
              .info(
                  "Exporter '{}' accepted a replay during reopen; abandoning the current record"
                      + " so it is redelivered in order from the rewound position",
                  getId());
          return ExportOutcome.ABORT_REPLAY;
        }
      } else {
        context.getLogger().warn("Error on exporting record with key {}", typedEvent.getKey(), ex);
      }
      return ExportOutcome.RETRY;
    } catch (final Exception ex) {
      context.getLogger().warn("Error on exporting record with key {}", typedEvent.getKey(), ex);
      return ExportOutcome.RETRY;
    }
  }

  void reopenExporter() {
    try {
      ThreadContextUtil.runCheckedWithClassLoader(
          exporter::close, exporter.getClass().getClassLoader());
    } catch (final Exception e) {
      context.getLogger().error("Error closing exporter '{}' during reopen", getId(), e);
    }
    openExporter();
  }

  void softPauseExporter() {
    phase = ExporterPhase.SOFT_PAUSED;
  }

  void hardPauseExporter() {
    phase = ExporterPhase.PAUSED;
  }

  /**
   * Resumes the exporter from either pause mode. Always flushes {@code lastAcknowledgedPosition}/
   * {@code lastExportedMetadata}.
   */
  void resumeExporter() {
    phase = ExporterPhase.EXPORTING;
    updateExporterState(lastAcknowledgedPosition, lastExportedMetadata);
  }

  private void export(final Record<?> record) {
    ThreadContextUtil.runWithClassLoader(
        () -> exporter.export(record), exporter.getClass().getClassLoader());
    lastUnacknowledgedPosition = record.getPosition();
  }

  /**
   * Replaces the exporter without losing its position or open state. Record delivery pauses until
   * the restart succeeds.
   *
   * @param onRestarted runs once the new exporter is configured and, if needed, opened
   */
  void restart(final ExporterDescriptor descriptor, final Runnable onRestarted) {
    LOG.debug("Restart exporter with id '{}'", getId());
    pendingRestart = new PendingRestart(descriptor, onRestarted);
    closingForRestart = true;
    close();
    reopenPending = false;
    // Run after any position updates queued by close().
    actor.submit(this::restartOnceClosed);
  }

  private void restartOnceClosed() {
    if (!closingForRestart) {
      // A later restart already took effect.
      return;
    }
    closingForRestart = false;
    replayPending |= lastUnacknowledgedPosition > position;
    if (pendingRestart == null || removed) {
      return;
    }
    if (!restartIfPending() && !retryingRestart) {
      retryingRestart = true;
      new BackOffRetryStrategy(actor, MAX_REOPEN_BACKOFF)
          .runWithRetry(this::restartIfPending, () -> removed)
          .onComplete((restarted, error) -> retryingRestart = false);
    }
  }

  /**
   * @return {@code false} if the restart failed or the current exporter is still closing
   */
  private boolean restartIfPending() {
    final var restart = pendingRestart;
    if (restart == null || removed) {
      return true;
    }
    if (closingForRestart) {
      return false;
    }
    final var descriptor = restart.descriptor();
    final var newContext = newContext(descriptor);
    try {
      exporter = descriptor.newInstance();
    } catch (final Exception e) {
      newContext.close();
      context.getLogger().error("Failed to restart exporter '{}'", getId(), e);
      return false;
    }
    context = newContext;
    closed = false;
    final var replaysBeforeOpen = replays;
    try {
      configureExporter();
      if (targetState == TargetState.OPEN) {
        openCurrentExporter();
      }
    } catch (final Exception e) {
      context.getLogger().error("Failed to restart exporter '{}'", getId(), e);
      close();
      return false;
    }
    pendingRestart = null;
    restart.onRestarted().run();
    // Failed restarts must not rewind the log for other exporters. Avoid a second replay if
    // open() already requested one.
    replayPending =
        replayPending && targetState == TargetState.OPEN && replays == replaysBeforeOpen;
    replayIfPending();
    return true;
  }

  /**
   * @return {@code false} if the replay was rejected
   */
  private boolean replayIfPending() {
    if (!replayPending) {
      return true;
    }
    if (!requestReplay(position)) {
      return false;
    }
    replayPending = false;
    return true;
  }

  /** Closes the exporter for good, ignoring any position it acknowledges from now on. */
  void remove() {
    removed = true;
    close();
  }

  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (pendingRestart == null) {
      targetState = TargetState.CONFIGURED;
    }
    try {
      ThreadContextUtil.runCheckedWithClassLoader(
          exporter::close, exporter.getClass().getClassLoader());
    } catch (final Exception e) {
      context.getLogger().error("Error on close", e);
    }
    closes++;
    try {
      context.close();
    } catch (final Exception e) {
      context.getLogger().error("Error on context.close", e);
    }
  }

  private enum TargetState {
    CONFIGURED,
    OPEN
  }

  private record PendingRestart(ExporterDescriptor descriptor, Runnable onRestarted) {}
}
