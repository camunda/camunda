/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDbTransaction;
import io.camunda.zeebe.logstreams.impl.Loggers;
import io.camunda.zeebe.logstreams.impl.log.LogStreamBatchReaderImpl;
import io.camunda.zeebe.logstreams.log.LogRecordAwaiter;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.logstreams.log.LogStreamBatchReader;
import io.camunda.zeebe.logstreams.log.LogStreamBatchReader.Batch;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.encoding.RecordMetadataBlock;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.retry.RecoverableRetryStrategy;
import io.camunda.zeebe.scheduler.retry.RetryStrategy;
import io.camunda.zeebe.stream.api.EventFilter;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.stream.api.RecordProcessor;
import io.camunda.zeebe.stream.api.state.KeyGeneratorControls;
import io.camunda.zeebe.stream.api.state.MutableLastProcessedPositionState;
import io.camunda.zeebe.stream.impl.metrics.ReplayMetrics;
import io.camunda.zeebe.stream.impl.records.RecordValues;
import io.camunda.zeebe.stream.impl.records.TypedRecordImpl;
import io.camunda.zeebe.util.CloseableSilently;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** Represents the state machine to replay events and rebuild the state. */
public final class ReplayStateMachine implements LogRecordAwaiter, CloseableSilently {

  private static final Logger LOG = Loggers.PROCESSOR_LOGGER;

  private static final String LOG_STMT_REPLAY_FINISHED = "Processor finished replay, with {}";
  private static final String ERROR_INCONSISTENT_LOG =
      "Expected that position '%d' of current event is higher then position '%d' of last event, but was not. Inconsistent log detected!";
  private static final String ERROR_MSG_EXPECTED_TO_READ_METADATA =
      "Expected to read the metadata for the record '%s', but an exception was thrown.";
  private static final String RETRY_OPERATION_REPLAY = "replayRetry";

  private final RecordMetadata metadata = new RecordMetadata();
  private final KeyGeneratorControls keyGeneratorControls;
  private final MutableLastProcessedPositionState lastProcessedPositionState;
  private final ActorControl actor;
  private final TypedRecordImpl typedEvent;

  private final RecordValues recordValues;

  private final RecordMetadataBlock recordTypeDecoder = new RecordMetadataBlock();
  private final EventFilter eventFilter =
      event -> {
        recordTypeDecoder.wrap(event.getMetadata(), event.getMetadataOffset());
        return recordTypeDecoder.recordType() == RecordType.EVENT;
      };

  private final LogStreamBatchReader logStreamBatchReader;

  private final TransactionContext transactionContext;
  private final RetryStrategy replayStrategy;

  private final BooleanSupplier abortCondition;
  // current iteration
  private long lastSourceEventPosition = StreamProcessor.UNSET_POSITION;
  private long batchSourceEventPosition = StreamProcessor.UNSET_POSITION;

  private long snapshotPosition;
  private long lastReadRecordPosition = StreamProcessor.UNSET_POSITION;
  private long lastReplayedEventPosition = StreamProcessor.UNSET_POSITION;

  private @Nullable ActorFuture<LastProcessingPositions> recoveryFuture;
  private @Nullable ZeebeDbTransaction zeebeDbTransaction;
  private final StreamProcessorMode streamProcessorMode;
  private final LogStream logStream;

  private State currentState = State.AWAIT_RECORD;
  private final BooleanSupplier shouldPause;
  private final ReplayMetrics replayMetrics;
  private final List<RecordProcessor> recordProcessors;
  private final int partitionId;
  private final EventDescription currentStateDescription = new EventDescription("idle");

  public ReplayStateMachine(
      final List<RecordProcessor> recordProcessors,
      final StreamProcessorContext context,
      final BooleanSupplier shouldReplayNext) {
    partitionId = context.getPartitionId();
    this.recordProcessors = recordProcessors;
    shouldPause = () -> !shouldReplayNext.getAsBoolean();
    actor = context.getActor();
    recordValues = context.getRecordValues();
    transactionContext = context.getTransactionContext();
    abortCondition = context.getAbortCondition();
    keyGeneratorControls = context.getKeyGeneratorControls();
    lastProcessedPositionState = context.getLastProcessedPositionState();

    typedEvent = new TypedRecordImpl(context.getLogStream().getPartitionId());
    replayStrategy =
        new RecoverableRetryStrategy(
            actor, context.getMaxRecoverableRetries(), RETRY_OPERATION_REPLAY);
    streamProcessorMode = context.getProcessorMode();
    logStream = context.getLogStream();
    logStreamBatchReader = new LogStreamBatchReaderImpl(context.getLogStreamReader());
    replayMetrics = new ReplayMetrics(context.getMeterRegistry());
  }

  /**
   * Replay events on the log stream to restore the state. It returns the position of the last
   * command that was processed on the stream. If no command was processed it returns {@link
   * StreamProcessor#UNSET_POSITION}.
   *
   * @return a ActorFuture with the position of the last processed command
   */
  ActorFuture<LastProcessingPositions> startRecover(final long snapshotPosition) {
    recoveryFuture = new CompletableActorFuture<>();
    this.snapshotPosition = snapshotPosition;
    lastSourceEventPosition =
        snapshotPosition > 0 ? snapshotPosition : StreamProcessor.UNSET_POSITION;

    // start after snapshot
    logStreamBatchReader.seekToNextBatch(snapshotPosition);

    LOG.info(
        "Processor starts replay of events. [snapshot-position: {}, replay-mode: {}]",
        snapshotPosition,
        streamProcessorMode);

    if (streamProcessorMode == StreamProcessorMode.REPLAY) {
      logStream.registerRecordAvailableListener(this);
    }

    replayNextEvent();

    return recoveryFuture;
  }

  @Override
  public void onRecordAvailable() {
    actor.call(
        () -> {
          if (currentState == State.AWAIT_RECORD) {
            replayNextEvent();
          }
        });
  }

  void replayNextEvent() {
    if (currentState == State.STOPPED || shouldPause.getAsBoolean()) {
      return;
    }

    try {
      if (logStreamBatchReader.hasNext()) {
        currentState = State.REPLAY_EVENT;

        final var replayDurationTimer = replayMetrics.startReplayDurationTimer();
        final var batch = logStreamBatchReader.next();
        replayStrategy
            .runWithRetry(() -> tryToReplayBatch(batch), abortCondition)
            .onComplete(
                (success, failure) -> {
                  if (failure instanceof final NoSuchProcessorException noProcessor) {
                    // it identifies the record itself and is classified by its type
                    throw noProcessor;
                  } else if (failure instanceof final IncompatibleStateException incompatible) {
                    // its owner reads the original failure
                    throw incompatible;
                  } else if (failure != null) {
                    throw new RuntimeException(
                        "Failed to replay batch at '%s %s'"
                            .formatted(batch.current(), typedEvent.getMetadata()),
                        failure);
                  } else {
                    // observe the replay duration
                    replayDurationTimer.close();
                    // the position should be visible only after the batch is replayed successfully
                    lastSourceEventPosition =
                        Math.max(lastSourceEventPosition, batchSourceEventPosition);
                    replayMetrics.setLastSourcePosition(lastSourceEventPosition);
                    actor.submit(this::replayNextEvent);
                  }
                });

      } else if (streamProcessorMode == StreamProcessorMode.PROCESSING) {
        onRecordsReplayed();

      } else {
        currentStateDescription.status("awaiting record to replay");
        currentState = State.AWAIT_RECORD;
      }

    } catch (final RuntimeException e) {
      final var message =
          String.format(
              "Failed to replay records. [snapshot-position: %d, last-read-record-position: %d, last-replayed-event-position: %d]",
              snapshotPosition, lastReadRecordPosition, lastReplayedEventPosition);
      requireNonNull(recoveryFuture).completeExceptionally(new RuntimeException(message, e));
    }
  }

  private boolean tryToReplayBatch(final Batch batch) throws Exception {
    final boolean onRetry = zeebeDbTransaction != null;
    if (onRetry) {
      requireNonNull(zeebeDbTransaction).rollback();
      // reading the whole batch from the beginning again
      batch.head();
    }

    final var transaction = requireNonNull(transactionContext.getCurrentTransaction());
    zeebeDbTransaction = transaction;
    try {
      transaction.run(
          () -> {
            batch.forEachRemaining(this::replayEvent);

            if (batchSourceEventPosition > snapshotPosition) {
              lastProcessedPositionState.markAsProcessed(batchSourceEventPosition);
            }
          });
    } catch (final IncompatibleStateException incompatible) {
      // terminal before any queued job can replay a later batch
      currentState = State.STOPPED;
      zeebeDbTransaction = null;
      try {
        transaction.rollback();
      } catch (final Exception rollbackError) {
        incompatible.addSuppressed(rollbackError);
      }
      throw incompatible;
    }

    transaction.commit();
    zeebeDbTransaction = null;

    return true;
  }

  private void replayEvent(final LoggedEvent currentEvent) {
    if (eventFilter.applies(currentEvent)
        && (currentEvent.getSourceEventPosition() > snapshotPosition
            || currentEvent.getSourceEventPosition()
                < 0)) { // some events might not have a source pointer
      readMetadata(currentEvent);
      final var value = recordValues.readRecordValue(currentEvent, metadata.getValueType());
      final var processor =
          recordProcessors.stream()
              .filter(p -> p.accepts(metadata.getValueType()))
              .findFirst()
              .orElse(null);
      if (value == null || processor == null) {
        throw NoSuchProcessorException.forRecord(UnprocessableRecord.of(currentEvent, metadata));
      }
      typedEvent.wrap(currentEvent, metadata, value);
      final var currentTypedEvent = typedEvent;
      LOG.trace("Replaying event {}: {}", currentTypedEvent.getPosition(), currentTypedEvent);
      currentStateDescription.set(
          "replaying event",
          currentTypedEvent.getPosition(),
          currentTypedEvent.getIntent(),
          currentTypedEvent.getValueType());

      processor.replay(currentTypedEvent);
      lastReplayedEventPosition = currentTypedEvent.getPosition();
    }

    // Advance the key counter for engine-authored records. EVENT records are always
    // engine-authored. Follow-up COMMAND records with sourceEventPosition >= 0 are also
    // engine-authored and may carry a nextKey()-allocated key with no corresponding event
    // (e.g. the command is rejected before any event is written for its key).
    // External COMMAND records (sourceEventPosition < 0) are excluded: they carry client-supplied
    // keys that may be anomalously large (root cause of issue #55571).
    // COMMAND_REJECTION records are excluded: they echo the originating command's key.
    if (Protocol.decodePartitionId(currentEvent.getKey()) == partitionId
        && isEngineAuthoredKeyRecord(currentEvent)) {
      keyGeneratorControls.setKeyIfHigher(currentEvent.getKey());
    }

    onRecordReplayed(currentEvent);
  }

  private boolean isEngineAuthoredKeyRecord(final LoggedEvent event) {
    // read the metadata explicitly. metadata object is updated only if the event was replayed. Not
    // for commands.
    recordTypeDecoder.wrap(event.getMetadata(), event.getMetadataOffset());
    final var recordType = recordTypeDecoder.recordType();
    return recordType == RecordType.EVENT
        || (recordType == RecordType.COMMAND && event.getSourceEventPosition() >= 0);
  }

  /**
   * Ends the replay and sets some important properties, especially completes the replay future with
   * the last processing positions.
   */
  private void onRecordsReplayed() {
    // Each event is caused by a command, the event points to the source command via the
    // source position (pointer). This means the last source position is equal to the last processed
    // position by the processing state machine, which we can backfill after replay.
    final var lastProcessedPosition = lastSourceEventPosition;
    currentStateDescription.status("replay finished");

    // The replay state machine reads all records, but only applies the events.
    // The last read record position can be used as lastWrittenPosition in order to
    // init the processing state machine.
    final var lastWrittenPosition = lastReadRecordPosition;
    final var lastProcessingPositions =
        new LastProcessingPositions(lastProcessedPosition, lastWrittenPosition);

    LOG.info(LOG_STMT_REPLAY_FINISHED, lastProcessingPositions);
    requireNonNull(recoveryFuture).complete(lastProcessingPositions);
  }

  /**
   * Stages meta data details of the current applied event. The stored properties are later used
   * after the replay is done.
   *
   * <p>It will schedule the next replay iteration.
   */
  private void onRecordReplayed(final LoggedEvent currentEvent) {
    replayMetrics.event();
    // release the reference to the event as soon as possible
    currentStateDescription.status("awaiting record to replay");
    final var sourceEventPosition = currentEvent.getSourceEventPosition();
    final var currentPosition = currentEvent.getPosition();

    // positions should always increase
    // if this is not the case we have some inconsistency in our log
    if (lastReadRecordPosition >= currentPosition) {
      throw new IllegalStateException(
          String.format(ERROR_INCONSISTENT_LOG, currentPosition, lastReadRecordPosition));
    }
    lastReadRecordPosition = currentPosition;

    // we need to keep track of the last source event position to know where to start with
    // processing after replay
    batchSourceEventPosition = sourceEventPosition;
  }

  /**
   * Reads the metadata of the current read event.
   *
   * @throws ProcessingException if an error occurs during reading the metadata
   */
  private void readMetadata(final LoggedEvent currentEvent) throws ProcessingException {
    try {
      metadata.reset();
      currentEvent.readMetadata(metadata);
    } catch (final Exception e) {
      final var errorMsg = String.format(ERROR_MSG_EXPECTED_TO_READ_METADATA, currentEvent);
      throw new ProcessingException(errorMsg, currentEvent, null, e);
    }
  }

  public long getLastSourceEventPosition() {
    return lastSourceEventPosition;
  }

  public long getLastReplayedEventPosition() {
    return lastReplayedEventPosition;
  }

  String describeCurrentState() {
    return currentStateDescription.toString();
  }

  @Override
  public void close() {
    logStream.removeRecordAvailableListener(this);
  }

  private enum State {
    AWAIT_RECORD,
    REPLAY_EVENT,
    STOPPED
  }
}
