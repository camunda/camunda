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
  private boolean open;
  private boolean closed;
  private @Nullable ExporterDescriptor restartWith;
  private boolean openOnRestart;
  private boolean closingForRestart;
  private boolean replayOnRestart;
  private boolean replayPending;
  private boolean retryingRestart;
  private long replays;
  private long closes;
  private Runnable onRestarted = () -> {};

  ExporterContainer(
      final ExporterDescriptor descriptor,
      final PartitionId partitionId,
      final String clusterId,
      final String licenseKey,
      final ExporterInitializationInfo initializationInfo,
      final MeterRegistry meterRegistry,
      final InstantSource clock,
      final ExporterReplayControl replayControl) {
    this.initializationInfo = initializationInfo;
    this.replayControl = replayControl;
    this.partitionId = partitionId;
    this.clusterId = clusterId;
    this.licenseKey = licenseKey;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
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
        clock);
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
    if (restartWith != null) {
      // the exporter is replaced, and the restart opens the new one
      openOnRestart = true;
      return;
    }
    LOG.debug("Open exporter with id '{}'", getId());
    replayAcceptedOnReopen = false;
    ThreadContextUtil.runWithClassLoader(
        () -> exporter.open(this), exporter.getClass().getClassLoader());
    open = true;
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
    if (restartWith != null) {
      // the new exporter may accept records that the current filter skips, so it gets them again
      replayOnRestart = replayOnRestart || position < eventPosition;
      return;
    }
    if (replayPending) {
      // the replay that the restart still owes starts from the position, so it must stay put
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
              // the task of an instance that was closed, before a restart, would act on it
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
    if (!reopenPending || removed || restartWith != null) {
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
    if (restartWith != null) {
      final var replaysBefore = replays;
      if (!restartIfPending()) {
        return ExportOutcome.RETRY;
      }
      if (replays != replaysBefore) {
        // the restart rewound the log reader, which redelivers this record in order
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
      if (position < typedEvent.getPosition()) {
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
   * Replaces the exporter with a new one from the given descriptor, such as one with new arguments,
   * keeping the position. The current exporter is closed first, which flushes what it has exported,
   * and the new one is opened if the current one was.
   *
   * <p>The new exporter is built in a later job, after the positions that the current exporter
   * acknowledged while closing are applied, so that it starts from them. Records that the current
   * exporter was given but didn't acknowledge are then replayed to the new one. Until the new
   * exporter is configured and opened, no record is delivered to it, and the restart is retried.
   *
   * @param onRestarted runs once the new exporter is configured and has set its record filter, and
   *     is opened if the current one was
   */
  void restart(final ExporterDescriptor descriptor, final Runnable onRestarted) {
    LOG.debug("Restart exporter with id '{}'", getId());
    openOnRestart = open || openOnRestart;
    closingForRestart = true;
    close();
    restartWith = descriptor;
    this.onRestarted = onRestarted;
    reopenPending = false;
    replayOnRestart = replayOnRestart || replayPending;
    replayPending = false;
    // submitted rather than run: the positions acknowledged while closing are queued with run,
    // which puts each job before the ones queued earlier, and a submitted job runs after them all
    actor.submit(this::restartOnceClosed);
  }

  private void restartOnceClosed() {
    if (!closingForRestart) {
      // a restart that was requested meanwhile already went ahead
      return;
    }
    closingForRestart = false;
    replayOnRestart = replayOnRestart || lastUnacknowledgedPosition > position;
    if (restartWith == null || removed) {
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
   * Builds, configures and opens the new exporter if a restart was requested and has not succeeded
   * yet.
   *
   * @return {@code false} if the restart failed, or waits for the current exporter's last
   *     acknowledgements
   */
  private boolean restartIfPending() {
    final var descriptor = restartWith;
    if (descriptor == null || removed) {
      return true;
    }
    if (closingForRestart) {
      return false;
    }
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
    final var opening = openOnRestart;
    final var replaysBeforeOpen = replays;
    try {
      configureExporter();
      restartWith = null;
      if (opening) {
        openExporter();
        openOnRestart = false;
      }
    } catch (final Exception e) {
      context.getLogger().error("Failed to restart exporter '{}'", getId(), e);
      restartWith = descriptor;
      close();
      return false;
    }
    onRestarted.run();
    // replayed only once the restart succeeds, so that a restart that keeps failing doesn't rewind
    // the log for the other exporters on every attempt; an exporter that requested a replay in
    // open() already chose where to resume
    replayPending = replayOnRestart && opening && replays == replaysBeforeOpen;
    replayOnRestart = false;
    replayIfPending();
    return true;
  }

  /**
   * Replays to the new exporter the records it may not have, if a restart left that to do.
   *
   * @return {@code false} if the replay was requested and rejected, and is still to do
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
    open = false;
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
}
