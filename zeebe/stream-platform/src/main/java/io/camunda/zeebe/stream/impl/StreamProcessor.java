/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl;

import static io.camunda.zeebe.util.Unit.unit;
import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.logstreams.impl.Loggers;
import io.camunda.zeebe.logstreams.log.LogRecordAwaiter;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.logstreams.log.LogStreamReader;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.clock.ActorClock;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.stream.api.RecordProcessor;
import io.camunda.zeebe.stream.api.StreamClock;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock.Modification;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.scheduling.ScheduledCommandCache.StageableScheduledCommandCache;
import io.camunda.zeebe.stream.impl.metrics.ScheduledTaskMetrics;
import io.camunda.zeebe.stream.impl.metrics.StreamProcessorMetrics;
import io.camunda.zeebe.stream.impl.records.RecordValues;
import io.camunda.zeebe.stream.impl.state.DbKeyGenerator;
import io.camunda.zeebe.stream.impl.state.StreamProcessorDbState;
import io.camunda.zeebe.util.exception.UnrecoverableException;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthIssue;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/*

+-------------------+
|                   |
|   ActorStarting   |
|                   |
+-------------------+
          |
          v
+-------------------+
|                   |                                    +-----------------+
|   Create Reader   |                                    |                 |
|                   |       ---------------------------> |    Actor close  | <-------------------------------
+-------------------+       |          |                 |                 |                                 |
          |                 |          |                 +-----------------+                                 |
          v                 |          |                                                                     |
+-------------------+       |          |                                                                     |
|                   |       |    +-----------+        +-------------+        +-----------------+      +------------+
|   Actor Started   |--------    |           |        |             |        |                 |      |            |
|                   |----------->|   Replay  |------->|   Replay    |------->| Create writer   | ---->|   Process  |
+-------------------+            |           |        |   Completed |        |                 |      |            |
                                 +-----------+        +-------------+        +-----------------+      +------------+
                                        |                                            |                      |
                                        |                                            |                      |
                                        |                                            |                      |
                                        v                                            |                      |
                                  +-------------+                                    |                      |
                                  |   Actor     |                                    |                      |
                                  |   Failed    |  <---------------------------------------------------------
                                  |             |
                                  +-------------+


https://textik.com/#f8692d3c3e76c699
*/
public class StreamProcessor extends Actor implements HealthMonitorable, LogRecordAwaiter {

  public static final long UNSET_POSITION = -1L;
  public static final Duration HEALTH_CHECK_TICK_DURATION = Duration.ofSeconds(5);

  /**
   * How long processing may sit at the pending-side-effects limit before it counts as a stall
   * rather than a normal, brief wait for the next commit. Well above a commit round trip under
   * healthy operation (milliseconds), so ordinary operation never crosses it.
   */
  public static final Duration PENDING_SIDE_EFFECTS_STALL_THRESHOLD = Duration.ofSeconds(30);

  public static final Duration SLOW_ON_RECOVERED_LISTENER_THRESHOLD = Duration.ofSeconds(1);

  private static final String ERROR_MESSAGE_RECOVER_FROM_SNAPSHOT_FAILED =
      "Expected to find event with the snapshot position %s in log stream, but nothing was found. Failed to recover '%s'.";
  private static final Logger LOG = Loggers.LOGSTREAMS_LOGGER;
  private final ActorSchedulingService actorSchedulingService;
  private final AtomicBoolean isOpened = new AtomicBoolean(false);
  private final List<StreamProcessorLifecycleAware> lifecycleAwareListeners;
  private final Set<FailureListener> failureListeners = new HashSet<>();
  private final StreamProcessorMetrics metrics;
  private final StageableScheduledCommandCache scheduledCommandCache;
  // Reused across ticks so the warning repeats at most once per
  // PENDING_SIDE_EFFECTS_STALL_THRESHOLD
  // for as long as the stall lasts, instead of once per health-check tick.
  private final Logger pendingSideEffectsStallLogger =
      new ThrottledLogger(LOG, PENDING_SIDE_EFFECTS_STALL_THRESHOLD);

  // log stream
  private final LogStream logStream;
  private final int partitionId;
  // snapshotting
  private final ZeebeDb zeebeDb;
  // processing
  private final StreamProcessorContext streamProcessorContext;
  private @Nullable LogStreamReader logStreamReader;
  private @Nullable LogStreamReader processingLogStreamReader;
  private @Nullable ProcessingStateMachine processingStateMachine;
  private @Nullable ReplayStateMachine replayStateMachine;

  private @Nullable CompletableActorFuture<Void> openFuture;
  private final CompletableActorFuture<Void> closeFuture = new CompletableActorFuture<>();
  private volatile long lastTickTime;
  private volatile boolean shouldProcess = true;
  private @Nullable ActorFuture<LastProcessingPositions> replayCompletedFuture;

  private final List<RecordProcessor> recordProcessors = new ArrayList<>();
  private @Nullable AsyncScheduleServiceContext asyncScheduleServiceContext;
  private volatile @Nullable String incompatibleStateReason;

  protected StreamProcessor(final StreamProcessorBuilder processorBuilder) {
    super("StreamProcessor", processorBuilder.getProcessingContext().partitionId());
    actorSchedulingService = processorBuilder.getActorSchedulingService();
    lifecycleAwareListeners = new ArrayList<>(processorBuilder.getLifecycleListeners());
    zeebeDb = processorBuilder.getZeebeDb();
    scheduledCommandCache = processorBuilder.scheduledCommandCache();

    streamProcessorContext =
        processorBuilder
            .getProcessingContext()
            .eventCache(new RecordValues())
            .actor(actor)
            .abortCondition(this::isClosed);
    logStream = streamProcessorContext.getLogStream();
    partitionId = logStream.getPartitionId();
    metrics = new StreamProcessorMetrics(streamProcessorContext.getMeterRegistry());
    metrics.initializeProcessorPhase(streamProcessorContext.getStreamProcessorPhase());
    recordProcessors.addAll(processorBuilder.getRecordProcessors());
  }

  public static StreamProcessorBuilder builder() {
    return new StreamProcessorBuilder();
  }

  @Override
  protected void onActorStarting() {
    final var reader = logStream.newLogStreamReader();
    logStreamReader = reader;
    streamProcessorContext.logStreamReader(reader);
    if (!isInReplayOnlyMode()) {
      // Only the processing state machine reads uncommitted records, and it is never created in
      // replay-only mode. Since an open reader defers deletion of the segment it sits on, opening
      // one here would hold on to a segment that nothing ever reads.
      final var processingReader = logStream.newUncommittedLogStreamReader();
      processingLogStreamReader = processingReader;
      streamProcessorContext.processingLogStreamReader(processingReader);
    }
  }

  @Override
  protected void onActorStarted() {
    try {
      final var startRecoveryTimer = metrics.startRecoveryTimer();
      LOG.debug("Recovering state of partition {} from snapshot", partitionId);
      final long snapshotPosition = recoverFromSnapshot();

      final var scheduledTaskMetrics =
          ScheduledTaskMetrics.of(streamProcessorContext.getMeterRegistry());

      final var actorServiceFactory =
          new ProcessingScheduleServiceFactory(
              streamProcessorContext::getStreamProcessorPhase,
              streamProcessorContext.getAbortCondition(),
              logStream::newLogStreamWriter,
              scheduledCommandCache,
              streamProcessorContext.getClock(),
              streamProcessorContext.getScheduledTaskCheckInterval(),
              scheduledTaskMetrics);

      final var asyncScheduleServiceContext =
          new AsyncScheduleServiceContext(
              actorSchedulingService, actorServiceFactory, streamProcessorContext.partitionId());
      this.asyncScheduleServiceContext = asyncScheduleServiceContext;

      final var processingScheduleService =
          new ExtendedProcessingScheduleServiceImpl(asyncScheduleServiceContext);
      streamProcessorContext.scheduleService(processingScheduleService);

      final var incompatibleState = initRecordProcessors();

      healthCheckTick();

      if (incompatibleState != null) {
        // the partition is installed and Raft keeps running, only this stream processor stops
        publishIncompatibleState(incompatibleState);
        requireNonNull(openFuture).complete(unit());
        stopOnIncompatibleState(incompatibleState);
        return;
      }

      replayStateMachine =
          new ReplayStateMachine(recordProcessors, streamProcessorContext, this::shouldProcessNext);

      requireNonNull(openFuture).complete(unit());

      replayCompletedFuture = replayStateMachine.startRecover(snapshotPosition);

      if (!shouldProcess) {
        setStateToPausedAndNotifyListeners();
      } else {
        streamProcessorContext.streamProcessorPhase(Phase.REPLAY);
        metrics.setStreamProcessorReplay();
      }

      if (isInReplayOnlyMode()) {
        replayCompletedFuture.onComplete(
            (v, error) -> {
              if (error != null) {
                onFailure(error);
              }
            });

      } else {
        replayCompletedFuture.onComplete(
            (lastProcessingPositions, error) -> {
              if (error != null) {
                onFailure(error);
              } else {
                onRecovered(lastProcessingPositions);
                // observe recovery time
                startRecoveryTimer.close();
              }
            });
      }
    } catch (final RuntimeException e) {
      onFailure(e);
    }
  }

  @Override
  protected void onActorClosing() {
    tearDown();
  }

  @Override
  protected void onActorClosed() {
    closeFuture.complete(unit());
    LOG.debug("Closed stream processor controller {}.", getName());
  }

  @Override
  protected void onActorCloseRequested() {
    if (!isFailed()) {
      lifecycleAwareListeners.forEach(StreamProcessorLifecycleAware::onClose);
    }
  }

  @Override
  public ActorFuture<Void> closeAsync() {
    if (isOpened.getAndSet(false)) {
      actor.run(
          () ->
              requireNonNull(asyncScheduleServiceContext)
                  .closeActors(actor)
                  .andThen(actor::close, actor));
    }

    return closeFuture;
  }

  @Override
  protected void handleFailure(final Throwable failure) {
    onFailure(failure);
  }

  @Override
  public void onActorFailed() {
    streamProcessorContext.streamProcessorPhase(Phase.FAILED);
    metrics.setStreamProcessorFailed();
    isOpened.set(false);
    lifecycleAwareListeners.forEach(StreamProcessorLifecycleAware::onFailed);
    tearDown();
    closeFuture.complete(unit());
  }

  private boolean shouldProcessNext() {
    return isOpened() && shouldProcess;
  }

  /**
   * Closes the reader that replay reads committed records from, at most once. In REPLAY mode replay
   * never finishes, so this only runs on shutdown; in PROCESSING mode it runs as soon as replay is
   * done.
   */
  private void closeReplayReader() {
    final var reader = logStreamReader;
    if (reader != null) {
      logStreamReader = null;
      reader.close();
    }
  }

  private void tearDown() {
    closeReplayReader();
    CloseHelper.close(processingLogStreamReader);
    logStream.removeAppendedRecordAvailableListener(this);
    CloseHelper.close(processingStateMachine);
    CloseHelper.close(replayStateMachine);
    scheduledCommandCache.clear();
  }

  private void healthCheckTick() {
    lastTickTime = ActorClock.currentTimeMillis();
    actor.schedule(HEALTH_CHECK_TICK_DURATION, this::healthCheckTick);
    warnIfStalledOnPendingSideEffects();
  }

  private void warnIfStalledOnPendingSideEffects() {
    if (processingStateMachine == null) {
      return;
    }

    final var stalledFor = processingStateMachine.getPendingSideEffectsBlockedDuration();
    if (stalledFor.compareTo(PENDING_SIDE_EFFECTS_STALL_THRESHOLD) >= 0) {
      pendingSideEffectsStallLogger.warn(
          "Processing on partition {} has been stalled for {} waiting for pending side effects to "
              + "commit. This can mean replication is lagging, or that maxPendingSideEffects is too "
              + "low for this partition's commit latency.",
          partitionId,
          stalledFor);
    }
  }

  private void startProcessing(final LastProcessingPositions lastProcessingPositions) {
    processingStateMachine =
        new ProcessingStateMachine(
            streamProcessorContext,
            this::shouldProcessNext,
            recordProcessors,
            scheduledCommandCache);

    // Processing reads uncommitted records, so it must be woken as soon as records are appended;
    // the later commit of those same records would tell it nothing new.
    logStream.registerAppendedRecordAvailableListener(this);

    // start reading
    lifecycleAwareListeners.forEach(this::notifyRecovered);
    processingStateMachine.startProcessing(lastProcessingPositions);
    if (!shouldProcess) {
      setStateToPausedAndNotifyListeners();
    }
  }

  // Listeners run synchronously on the actor before the first command is read, so a slow one
  // delays processing without any other trace. Log the ones that exceed the threshold.
  private void notifyRecovered(final StreamProcessorLifecycleAware listener) {
    final var clock = streamProcessorContext.getMeterRegistry().config().clock();
    final long startNanos = clock.monotonicTime();
    try {
      listener.onRecovered(streamProcessorContext);
    } finally {
      // Recorded in finally so a listener that throws still shows up as slow, if it was.
      final var duration = Duration.ofNanos(clock.monotonicTime() - startNanos);
      metrics.observeOnRecoveredListenerDuration(listener.getClass().getName(), duration);
      if (duration.compareTo(SLOW_ON_RECOVERED_LISTENER_THRESHOLD) > 0) {
        LOG.warn(
            "onRecovered listener {} on partition {} took {}, longer than {}; processing is delayed"
                + " until all listeners return",
            listener.getClass().getName(),
            partitionId,
            duration,
            SLOW_ON_RECOVERED_LISTENER_THRESHOLD);
      }
    }
  }

  public ActorFuture<Void> openAsync(final boolean pauseOnStart) {
    if (isOpened.compareAndSet(false, true)) {
      shouldProcess = !pauseOnStart;
      openFuture = new CompletableActorFuture<>();
      actorSchedulingService.submitActor(this);
    }
    return requireNonNull(openFuture);
  }

  /**
   * @return the failure of a record processor that cannot run the recovered state, which must stop
   *     this stream processor once it is open; {@code null} if all can run it
   */
  private @Nullable IncompatibleStateException initRecordProcessors() {
    final var processorContext =
        new RecordProcessorContextImpl(
            partitionId,
            streamProcessorContext.getScheduleService(),
            zeebeDb,
            streamProcessorContext.getTransactionContext(),
            streamProcessorContext.getPartitionCommandSender(),
            streamProcessorContext.getKeyGeneratorControls(),
            streamProcessorContext.getClock(),
            streamProcessorContext.getMeterRegistry());

    try {
      recordProcessors.forEach(processor -> processor.init(processorContext));
    } catch (final IncompatibleStateException e) {
      return e;
    }

    lifecycleAwareListeners.addAll(processorContext.getLifecycleListeners());
    return null;
  }

  private long recoverFromSnapshot() {
    final TransactionContext transactionContext = zeebeDb.createContext();
    streamProcessorContext.transactionContext(transactionContext);
    streamProcessorContext.keyGeneratorControls(
        new DbKeyGenerator(partitionId, zeebeDb, transactionContext));

    final StreamProcessorDbState streamProcessorDbState =
        new StreamProcessorDbState(zeebeDb, transactionContext);
    streamProcessorContext.lastProcessedPositionState(
        streamProcessorDbState.getLastProcessedPositionState());

    final long snapshotPosition =
        streamProcessorDbState
            .getLastProcessedPositionState()
            .getLastSuccessfulProcessedRecordPosition();

    final var logStreamReader = requireNonNull(this.logStreamReader);
    final boolean failedToRecoverReader = !logStreamReader.seekToNextEvent(snapshotPosition);
    if (failedToRecoverReader
        && streamProcessorContext.getProcessorMode() == StreamProcessorMode.PROCESSING) {
      throw new IllegalStateException(
          String.format(ERROR_MESSAGE_RECOVER_FROM_SNAPSHOT_FAILED, snapshotPosition, getName()));
    }

    LOG.info(
        "Recovered state of partition {} from snapshot at position {}",
        partitionId,
        snapshotPosition);
    return snapshotPosition;
  }

  private void onRecovered(final LastProcessingPositions lastProcessingPositions) {
    // Replay is the only consumer of the committed reader, and it is done: it is reached only in
    // PROCESSING mode, where the replay state machine never registers as a record-available
    // listener and so is never woken again. Leaving the reader open would pin the oldest log
    // position that any reader still needs, keeping segments (and, in the test log storage, every
    // appended entry) alive for the lifetime of the partition.
    closeReplayReader();

    final var writer = logStream.newLogStreamWriter();
    streamProcessorContext.logStreamWriter(writer);
    streamProcessorContext.streamProcessorPhase(Phase.PROCESSING);
    metrics.setStreamProcessorProcessing();

    requireNonNull(asyncScheduleServiceContext)
        .submitActors(actor)
        .onComplete(
            (ignored, error) -> {
              if (error != null) {
                onFailure(error);
                return;
              }
              startProcessing(lastProcessingPositions);
            },
            actor);
  }

  /**
   * A record read from the log that this broker cannot process is expected while a rolling update
   * is in progress if it was written by a newer broker version, and a genuine error otherwise.
   */
  private void onUnprocessableRecord(
      final NoSuchProcessorException error, final UnprocessableRecord record) {
    final var inReplayMode =
        streamProcessorContext.getProcessorMode() == StreamProcessorMode.REPLAY;
    if (record.isFromNewerVersion()) {
      logRecordFromNewerVersion(record);
      // Reporting a leader as dead stops the partition on this broker. A record from a newer
      // version only means this broker cannot lead until it is upgraded. A follower has to say so
      // as well, or it would campaign for leadership it cannot exercise.
      final var onRecordFromNewerVersion = streamProcessorContext.getOnRecordFromNewerVersion();
      failActor(error, true, () -> onRecordFromNewerVersion.accept(record.brokerVersion()));
    } else {
      onFailure(error, inReplayMode);
    }
  }

  private void logRecordFromNewerVersion(final UnprocessableRecord record) {
    final var valueType = record.valueType();
    final var valueTypeDescription =
        valueType == ValueType.NULL_VAL || valueType == ValueType.SBE_UNKNOWN
            ? "unknown"
            : valueType.name();
    LOG.warn(
        "Stopping at record [position: {}, valueType: {}] written by broker version {}, which is "
            + "newer than this broker's version {}. This is expected during a rolling upgrade. "
            + "This broker must be upgraded to at least version {} to proceed.",
        record.position(),
        valueTypeDescription,
        record.brokerVersion(),
        RecordMetadata.CURRENT_BROKER_VERSION,
        record.brokerVersion());
  }

  private void onIncompatibleState(final IncompatibleStateException failure) {
    publishIncompatibleState(failure);
    stopOnIncompatibleState(failure);
  }

  private void publishIncompatibleState(final IncompatibleStateException failure) {
    final var reason = failure.getMessage();
    LOG.error("Stopping the stream processor of partition {}: {}", partitionId, reason);
    incompatibleStateReason = reason;
  }

  private void stopOnIncompatibleState(final IncompatibleStateException failure) {
    final var onIncompatibleState = streamProcessorContext.getOnIncompatibleState();
    failActor(failure, true, () -> onIncompatibleState.accept(failure));
  }

  private void onFailure(final Throwable throwable) {
    if (throwable instanceof final IncompatibleStateException incompatibleState) {
      onIncompatibleState(incompatibleState);
      return;
    }
    if (throwable instanceof final NoSuchProcessorException noProcessor) {
      onUnprocessableRecord(noProcessor, noProcessor.unprocessableRecord());
      return;
    }
    onFailure(
        throwable,
        streamProcessorContext.getProcessorMode() == StreamProcessorMode.REPLAY
            && !(throwable instanceof UnrecoverableException));
  }

  private void onFailure(final Throwable throwable, final boolean reportUnhealthy) {
    LOG.error("Actor {} failed in phase {}.", getName(), actor.getLifecyclePhase(), throwable);
    failActor(throwable, reportUnhealthy);
  }

  /**
   * Fails the actor and reports the failure.
   *
   * @param reportUnhealthy whether to report this processor as unhealthy, which is not critical, or
   *     as dead, which stops the partition on this broker
   */
  private void failActor(final Throwable throwable, final boolean reportUnhealthy) {
    failActor(throwable, reportUnhealthy, () -> {});
  }

  private void failActor(
      final Throwable throwable, final boolean reportUnhealthy, final Runnable afterReported) {
    // The context does not exist yet if we fail while recovering from the snapshot; there are no
    // async actors to close then, but we must still fail the actor and notify everyone waiting.
    final ActorFuture<Void> actorsClosed =
        asyncScheduleServiceContext != null
            ? asyncScheduleServiceContext.closeActors(actor)
            : CompletableActorFuture.completed();

    actorsClosed.onComplete(
        (v, t) -> {
          actor.fail(throwable);
          final var actorClock = ActorClock.current();
          final var instant = actorClock != null ? actorClock.instant() : Instant.now();
          final var future = requireNonNull(openFuture);
          if (!future.isDone()) {
            future.completeExceptionally(throwable);
          }

          if (reportUnhealthy) {
            // Not critical: the partition keeps running on this broker
            final var report =
                HealthReport.unhealthy(this)
                    .withIssue(new HealthIssue(incompatibleStateReason, throwable, null, instant));
            failureListeners.forEach(l -> l.onFailure(report));
          } else {
            // Dead, so that all related services are shut down
            // (https://github.com/camunda/camunda/issues/16180)
            final var report = HealthReport.dead(this).withIssue(throwable, instant);
            failureListeners.forEach(l -> l.onUnrecoverableFailure(report));
          }
          afterReported.run();
        });
  }

  public boolean isOpened() {
    return isOpened.get();
  }

  public boolean isClosed() {
    return !isOpened.get();
  }

  public boolean isFailed() {
    return streamProcessorContext.getStreamProcessorPhase() == Phase.FAILED;
  }

  public ActorFuture<Long> getLastProcessedPositionAsync() {
    return callUnlessIncompatible(
        () -> {
          if (isInReplayOnlyMode() || processingStateMachine == null) {
            final var replayStateMachine = requireNonNull(this.replayStateMachine);
            return replayStateMachine.getLastSourceEventPosition();
          } else {
            return processingStateMachine.getLastSuccessfulProcessedRecordPosition();
          }
        });
  }

  private boolean isInReplayOnlyMode() {
    return streamProcessorContext.getProcessorMode() == StreamProcessorMode.REPLAY;
  }

  public ActorFuture<Long> getLastWrittenPositionAsync() {
    return callUnlessIncompatible(
        () -> {
          if (isInReplayOnlyMode()) {
            final var replayStateMachine = requireNonNull(this.replayStateMachine);
            return replayStateMachine.getLastReplayedEventPosition();
          } else if (processingStateMachine == null) {
            // StreamProcessor is still replay mode
            return StreamProcessor.UNSET_POSITION;
          } else {
            return processingStateMachine.getLastWrittenPosition();
          }
        });
  }

  @Override
  public String componentName() {
    return getName();
  }

  @Override
  public HealthReport getHealthReport() {
    final var actorClock = ActorClock.current();
    final var instant = actorClock != null ? actorClock.instant() : Instant.now();
    final var reason = incompatibleStateReason;
    if (reason != null) {
      return HealthReport.unhealthy(this).withMessage(reason, instant);
    }
    if (actor.isClosed()) {
      return HealthReport.unhealthy(this).withMessage("actor is closed", instant);
    }

    if (processingStateMachine != null && !processingStateMachine.isMakingProgress()) {
      return HealthReport.unhealthy(this)
          .withMessage("Processing not making progress. It is in an error handling loop.", instant);
    }

    // A processor stalled here keeps ticking normally: it is not blocked in a runUntilDone loop,
    // it is simply choosing not to read further records, so the check below would not catch it.
    if (processingStateMachine != null) {
      final var stalledFor = processingStateMachine.getPendingSideEffectsBlockedDuration();
      if (stalledFor.compareTo(PENDING_SIDE_EFFECTS_STALL_THRESHOLD) >= 0) {
        return HealthReport.unhealthy(this)
            .withMessage(
                "Processing has been stalled for "
                    + stalledFor
                    + " waiting for pending side effects to commit",
                instant);
      }
    }

    // If healthCheckTick was not invoked it indicates the actor is blocked in a runUntilDone loop.
    if (ActorClock.currentTimeMillis() - lastTickTime > HEALTH_CHECK_TICK_DURATION.toMillis() * 2) {
      final StringBuilder message = new StringBuilder("actor appears blocked, ");
      if (processingStateMachine != null) {
        message.append(processingStateMachine.describeCurrentState());
      } else if (replayStateMachine != null) {
        message.append(replayStateMachine.describeCurrentState());
      } else {
        message.append("in phase ").append(streamProcessorContext.getStreamProcessorPhase());
      }
      return HealthReport.unhealthy(this).withMessage(message.toString(), instant);
    } else if (streamProcessorContext.getStreamProcessorPhase() == Phase.FAILED) {
      return HealthReport.unhealthy(this).withMessage("in failed phase", instant);
    } else {
      return HealthReport.healthy(this);
    }
  }

  @Override
  public void addFailureListener(final FailureListener failureListener) {
    actor.run(() -> failureListeners.add(failureListener));
  }

  @Override
  public void removeFailureListener(final FailureListener failureListener) {
    actor.run(() -> failureListeners.remove(failureListener));
  }

  public ActorFuture<Phase> getCurrentPhase() {
    return actor.call(streamProcessorContext::getStreamProcessorPhase);
  }

  public ActorFuture<Void> pauseProcessing() {
    return callUnlessIncompatible(
        () -> {
          if (shouldProcess) {
            setStateToPausedAndNotifyListeners();
          }
          return null;
        });
  }

  public ActorFuture<Boolean> hasProcessingReachedTheEnd() {
    return actor.call(
        () ->
            processingStateMachine != null
                && !isInReplayOnlyMode()
                && processingStateMachine.hasReachedEnd());
  }

  private void setStateToPausedAndNotifyListeners() {
    if (isInReplayOnlyMode() || !requireNonNull(replayCompletedFuture).isDone()) {
      LOG.debug("Paused replay for partition {}", partitionId);
    } else {
      lifecycleAwareListeners.forEach(StreamProcessorLifecycleAware::onPaused);
      LOG.debug("Paused processing for partition {}", partitionId);
    }

    shouldProcess = false;
    streamProcessorContext.streamProcessorPhase(Phase.PAUSED);
    metrics.setStreamProcessorPaused();
  }

  public ActorFuture<Void> resumeProcessing() {
    return callUnlessIncompatible(
        () -> {
          if (!shouldProcess) {
            shouldProcess = true;
            if (isInReplayOnlyMode() || !requireNonNull(replayCompletedFuture).isDone()) {
              streamProcessorContext.streamProcessorPhase(Phase.REPLAY);
              metrics.setStreamProcessorReplay();
              final var replayStateMachine = requireNonNull(this.replayStateMachine);
              actor.submit(replayStateMachine::replayNextEvent);
              LOG.debug("Resumed replay for partition {}", partitionId);
            } else {
              // we only want to call the lifecycle listeners on processing resume
              // since the listeners are not recovered yet
              lifecycleAwareListeners.forEach(StreamProcessorLifecycleAware::onResumed);
              streamProcessorContext.streamProcessorPhase(Phase.PROCESSING);
              metrics.setStreamProcessorProcessing();
              if (processingStateMachine != null) {
                actor.submit(processingStateMachine.getReadNextRecordTask());
              }
              LOG.debug("Resumed processing for partition {}", partitionId);
            }
          }
          return null;
        });
  }

  /**
   * Like {@link io.camunda.zeebe.scheduler.ActorControl#call}, but once this stream processor has
   * stopped on an incompatible state, it fails the future like a call on a closed actor. The call
   * may need replay objects that do not exist then, and throwing would fail the actor a second
   * time.
   */
  private <T> ActorFuture<T> callUnlessIncompatible(final Callable<T> call) {
    return actor
        .call(
            () ->
                incompatibleStateReason != null
                    ? CompletableActorFuture.<T>completedExceptionally(
                        new RuntimeException("Actor is closed"))
                    : CompletableActorFuture.completed(call.call()))
        .andThen(future -> future, Runnable::run);
  }

  @Override
  public void onRecordAvailable() {
    final var processingStateMachine = requireNonNull(this.processingStateMachine);
    actor.run(processingStateMachine.getReadNextRecordTask());
  }

  /**
   * Returns an immutable clock fixed at the time of the call, and with the current modification. We
   * do not return the instant source but really a fixed time since the instant source may not
   * always be thread safe.
   *
   * <p>NOTE: this method is mostly for visibility to allow us to debug timing issues.
   */
  public ActorFuture<StreamClock> getClock() {
    return actor.call(
        () -> {
          final var clock = streamProcessorContext.getClock();
          return new ImmutableStreamClock(clock.instant(), clock.currentModification());
        });
  }

  private record ImmutableStreamClock(Instant instant, Modification currentModification)
      implements StreamClock {}

  public enum Phase {
    INITIAL,
    REPLAY,
    PROCESSING,
    FAILED,
    PAUSED,
  }
}
