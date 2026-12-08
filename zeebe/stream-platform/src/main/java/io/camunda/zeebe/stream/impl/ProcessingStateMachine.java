/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl;

import static java.util.Objects.requireNonNull;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDbTransaction;
import io.camunda.zeebe.logstreams.impl.Loggers;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamReader;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.log.LogStreamWriter.WriteFailure;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.logstreams.log.WriteContext;
import io.camunda.zeebe.protocol.impl.encoding.InternalOperationReference;
import io.camunda.zeebe.protocol.impl.encoding.RecordMetadataBlock;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.error.ErrorRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ErrorIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.scheduler.ActorControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.retry.AbortableDelayedRetryStrategy;
import io.camunda.zeebe.scheduler.retry.RecoverableRetryStrategy;
import io.camunda.zeebe.scheduler.retry.RetryStrategy;
import io.camunda.zeebe.stream.api.EmptyProcessingResult;
import io.camunda.zeebe.stream.api.EventFilter;
import io.camunda.zeebe.stream.api.ProcessingResponse;
import io.camunda.zeebe.stream.api.ProcessingResult;
import io.camunda.zeebe.stream.api.ProcessingResultBuilder;
import io.camunda.zeebe.stream.api.RecordProcessor;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock;
import io.camunda.zeebe.stream.api.records.ExceededBatchRecordSizeException;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.scheduling.ScheduledCommandCache;
import io.camunda.zeebe.stream.api.state.MutableLastProcessedPositionState;
import io.camunda.zeebe.stream.impl.metrics.ProcessingMetrics;
import io.camunda.zeebe.stream.impl.records.RecordValues;
import io.camunda.zeebe.stream.impl.records.TypedRecordImpl;
import io.camunda.zeebe.stream.impl.records.UnwrittenRecord;
import io.camunda.zeebe.util.CloseableSilently;
import io.camunda.zeebe.util.ExponentialBackoffRetryDelay;
import io.camunda.zeebe.util.exception.RecoverableException;
import io.camunda.zeebe.util.exception.UnrecoverableException;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Represents the processing state machine, which is executed on normal processing.
 *
 * <pre>
 *
 * +-----------------------+            +--------------------+
 * |                       |            |                    |      exception
 * | tryToReadNextRecord() |----------->|  processCommand()  |------------------+
 * |                       |            |                    |                  v
 * +-----------------------+            +--------------------+       +---------------+
 *           ^                             |                         |               |------+
 *           |                             |         +-------------->|   onError()   |      | exception
 *           |                             |         |  exception    |               |<-----+
 *           |                     +-------v-------------+           +---------------+
 *           |                     |                     |                 |
 *           |                     |   writeRecords()    |                 |
 *           |                     |                     |<----------------+
 * +----------------------+        +---------------------+
 * |                      |                 |
 * | executeSideEffects() |                 v
 * |                      |       +----------------------+
 * +----------------------+       |                      |
 *           ^                    |     updateState()    |
 *           +--------------------|                      |
 *                                +----------------------+
 *                                              |
 *                                              | exception
 *                                              |
 *                                    +---------v----+
 *                                    |              |
 *                                    |   FAILED     |
 *                                    |              |
 *                                    +--------------+
 *
 * </pre>
 */
public final class ProcessingStateMachine implements CloseableSilently {

  /**
   * Warn message when the batch processing exceeded the maximum message size. If this message is
   * ever changed, please also update the string in IdentitySetupOnStartupTest as it depends on it.
   */
  public static final String WARN_MESSAGE_BATCH_PROCESSING_RETRY =
      "Expected to process commands in a batch, but exceeded the resulting batch size after processing {} commands (maxCommandsInBatch: {}).";

  private static final String INSTRUMENTATION_SCOPE_NAME = "io.camunda.zeebe.broker";
  private static final Logger LOG = Loggers.PROCESSOR_LOGGER;
  private static final String ERROR_MESSAGE_WRITE_RECORD_ABORTED =
      "Expected to write one or more follow-up records for record '{} {}' without errors, but exception was thrown.";
  private static final String ERROR_MESSAGE_ROLLBACK_ABORTED =
      "Expected to roll back the current transaction for record '{} {}' successfully, but exception was thrown.";
  private static final String ERROR_MESSAGE_PROCESSING_FAILED_RETRY_PROCESSING =
      "Expected to process record '{} {}' successfully on stream processor, but caught recoverable exception. Retry processing.";
  private static final String ERROR_MESSAGE_PROCESSING_FAILED_UNRECOVERABLE =
      "Expected to process record '%s %s' successfully on stream processor, but caught unrecoverable exception.";
  private static final String NOTIFY_PROCESSED_LISTENER_ERROR_MESSAGE =
      "Expected to invoke processed listener for record {} successfully, but exception was thrown.";
  private static final String NOTIFY_SKIPPED_LISTENER_ERROR_MESSAGE =
      "Expected to invoke skipped listener for record '{} {}' successfully, but exception was thrown.";
  private static final Duration PROCESSING_RETRY_DELAY = Duration.ofMillis(250);
  // Backoff for retrying to write a record when the log stream is backpressured (e.g. by the
  // exporter). Kept lower than the general exponential backoff default so that a single stalled
  // write does not add excessive tail latency to processing.
  private static final Duration WRITE_RETRY_BACKOFF_MAX_DELAY = Duration.ofMillis(10);
  private static final Duration WRITE_RETRY_BACKOFF_MIN_DELAY = Duration.ofMillis(1);
  private static final double WRITE_RETRY_BACKOFF_FACTOR = 1.2;
  private static final String ERROR_MESSAGE_HANDLING_PROCESSING_ERROR_FAILED =
      "Expected to process command '{} {}' successfully on stream processor, but caught unexpected exception. Failed to handle the exception gracefully.";
  private static final String RETRY_OPERATION_WRITE = "writeRetry";
  private static final String RETRY_OPERATION_UPDATE_STATE = "updateStateRetry";
  private final RecordMetadataBlock recordTypeDecoder = new RecordMetadataBlock();
  private final EventFilter processingFilter;
  private final EventFilter isEventOrRejection =
      event -> {
        recordTypeDecoder.wrap(event.getMetadata(), event.getMetadataOffset());
        final var recordType = recordTypeDecoder.recordType();
        return recordType == RecordType.EVENT || recordType == RecordType.COMMAND_REJECTION;
      };
  private final MutableLastProcessedPositionState lastProcessedPositionState;
  private final RecordMetadata metadata = new RecordMetadata();
  private final ActorControl actor;
  // When comparing partition CPU profiles, use a named reusable task so this path is aggregated
  // under stable frames instead of being split across synthetic lambda frames.
  private final ReadNextRecordTask readNextRecordTask = new ReadNextRecordTask();
  private final LogStreamReader logStreamReader;
  private final TransactionContext transactionContext;
  private final RetryStrategy writeRetryStrategy;
  private final RetryStrategy updateStateRetryStrategy;
  private final BooleanSupplier shouldProcessNext;
  private final BooleanSupplier abortCondition;
  private final RecordValues recordValues;
  private final TypedRecordImpl typedCommand;
  private final StreamProcessorListener streamProcessorListener;
  private final PreviousRecord previousRecord = new PreviousRecord();
  // current iteration
  private @Nullable LoggedEvent currentRecord;
  private @Nullable ZeebeDbTransaction zeebeDbTransaction;
  private long writtenPosition = StreamProcessor.UNSET_POSITION;
  private long lastSuccessfulProcessedRecordPosition = StreamProcessor.UNSET_POSITION;
  private long lastWrittenPosition = StreamProcessor.UNSET_POSITION;
  private int onErrorRetries;
  // Used for processing duration metrics
  private @Nullable CloseableSilently processingTimer;
  private boolean reachedEnd = true;
  private final StreamProcessorContext context;
  private final List<RecordProcessor> recordProcessors;
  private @Nullable ProcessingResult currentProcessingResult;
  private InternalOperationReference processedCommandInternalOperation =
      InternalOperationReference.NONE;
  private @Nullable List<LogAppendEntry> pendingWrites;
  private @Nullable Collection<ProcessingResponse> pendingResponses;
  private @Nullable RecordProcessor currentProcessor;
  private final LogStreamWriter logStreamWriter;
  private boolean inProcessing;
  private final int maxCommandsInBatch;
  private final int maxPendingSideEffects;
  private int processedCommandsCount;
  private final ProcessingMetrics processingMetrics;
  private final SideEffectRunner sideEffectRunner;
  private final ScheduledCommandCache scheduledCommandCache;
  private volatile ErrorHandlingPhase errorHandlingPhase = ErrorHandlingPhase.NO_ERROR;
  private final ControllableStreamClock clock;
  private final EventDescription currentStateDescription = new EventDescription("idle");
  private final int partitionId;
  private final PartitionId partition;
  private final @Nullable Tracer tracer;
  // Only set while a command is processed whose metadata carries a sampled trace context
  private @Nullable ProcessingTrace trace;

  public ProcessingStateMachine(
      final StreamProcessorContext context,
      final BooleanSupplier shouldProcessNext,
      final List<RecordProcessor> recordProcessors,
      final ScheduledCommandCache scheduledCommandCache) {
    this.context = context;
    this.recordProcessors = recordProcessors;
    this.scheduledCommandCache = scheduledCommandCache;
    actor = context.getActor();
    recordValues = context.getRecordValues();
    logStreamReader = context.getProcessingLogStreamReader();
    logStreamWriter = context.getLogStreamWriter();
    transactionContext = context.getTransactionContext();
    abortCondition = context.getAbortCondition();
    lastProcessedPositionState = context.getLastProcessedPositionState();
    maxCommandsInBatch = context.getMaxCommandsInBatch();
    maxPendingSideEffects = context.getMaxPendingSideEffects();

    // Waiting between write attempts is safe: processing of the next record is guarded by
    // `inProcessing`, and no other job on this actor touches the open transaction or writes to
    // the log stream, so the actor may serve unrelated jobs while backing off.
    writeRetryStrategy =
        new AbortableDelayedRetryStrategy(
            actor,
            new ExponentialBackoffRetryDelay(
                WRITE_RETRY_BACKOFF_MAX_DELAY,
                WRITE_RETRY_BACKOFF_MIN_DELAY,
                WRITE_RETRY_BACKOFF_FACTOR),
            RETRY_OPERATION_WRITE);
    updateStateRetryStrategy =
        new RecoverableRetryStrategy(
            actor, context.getMaxRecoverableRetries(), RETRY_OPERATION_UPDATE_STATE);
    this.shouldProcessNext = shouldProcessNext;

    partitionId = context.getLogStream().getPartitionId();
    partition = context.partitionId();
    typedCommand = new TypedRecordImpl(partitionId);

    streamProcessorListener = context.getStreamProcessorListener();
    processingMetrics = new ProcessingMetrics(context.getMeterRegistry());
    sideEffectRunner =
        new SideEffectRunner(
            context.getPartitionId(),
            actor,
            processingMetrics,
            context.getCommandResponseWriter(),
            maxPendingSideEffects,
            readNextRecordTask);
    context.getLogStream().registerCommittedPositionListener(sideEffectRunner);
    clock = context.getClock();
    final var openTelemetry = context.getOpenTelemetry();
    tracer =
        openTelemetry == null || openTelemetry == OpenTelemetry.noop()
            ? null
            : openTelemetry.getTracer(INSTRUMENTATION_SCOPE_NAME);
    final EventFilter commandFilter =
        event -> {
          recordTypeDecoder.wrap(event.getMetadata(), event.getMetadataOffset());
          return recordTypeDecoder.recordType() == RecordType.COMMAND;
        };
    final var contextFilter = context.processingFilter();
    // Evaluated only for commands that are not marked to skip, so a rejection by the context
    // filter is the only way a traced command gets here without being processed.
    final EventFilter tracedContextFilter =
        tracer == null
            ? contextFilter
            : record -> {
              if (contextFilter.applies(record)) {
                return true;
              }
              traceSkippedCommand(record);
              return false;
            };
    processingFilter =
        commandFilter.and(record -> !record.shouldSkipProcessing()).and(tracedContextFilter);
  }

  String describeCurrentState() {
    return currentStateDescription.toString();
  }

  Runnable getReadNextRecordTask() {
    return readNextRecordTask;
  }

  private void traceSkippedCommand(final LoggedEvent skipped) {
    metadata.reset();
    skipped.readMetadata(metadata);
    if (metadata.hasTraceContext()) {
      ProcessingTrace.recordSkipped(
          requireNonNull(tracer),
          partition,
          metadata,
          skipped.getPosition(),
          skipped.getKey(),
          clock.millis() - skipped.getTimestamp());
    }
  }

  private void skipRecord() {
    final var skipped = requireNonNull(currentRecord);
    notifySkippedListener(skipped);
    markProcessingCompleted();
    actor.submit(readNextRecordTask);
    processingMetrics.eventSkipped();
  }

  void markProcessingCompleted() {
    final var currentRecord = requireNonNull(this.currentRecord);
    final var position = currentRecord.getPosition();
    currentStateDescription.set(
        "finished processing", position, metadata.getIntent(), metadata.getValueType());
    previousRecord.set(position, isEventOrRejection.applies(currentRecord));
    this.currentRecord = null;
    trace = null;
    inProcessing = false;
    if (onErrorRetries > 0) {
      onErrorRetries = 0;
      updateErrorHandlingPhase(ErrorHandlingPhase.NO_ERROR);
    }
  }

  void tryToReadNextRecord() {
    if (inProcessing) {
      return;
    }

    // NOTE: hasNext() may advance the underlying storage reader and can switch/close segment
    // readers. When crossing a segment boundary, the previous segment may be unmapped.
    // currentRecord cannot be dereferenced until `.next()` is called
    final var hasNext = logStreamReader.hasNext();

    if (previousRecord.present) {
      // All commands cause a follow-up event or rejection, which means the processor
      // reached the end of the log if:
      //  * the last record was an event or rejection
      //  * and there is no next record on the log
      //  * and this was the last record written (records that have been written to the dispatcher
      //    might not be written to the log yet, which means they will appear shortly after this)
      reachedEnd =
          previousRecord.eventOrRejection
              && !hasNext
              && lastWrittenPosition <= previousRecord.position;
    }

    if (shouldProcessNext.getAsBoolean() && hasNext) {
      if (!sideEffectRunner.hasCapacity()) {
        // Stop before consuming the record, so no seek is needed once capacity frees up. The
        // runner wakes us again when it drains an entry.
        return;
      }

      final var currentRecord = logStreamReader.next();
      this.currentRecord = currentRecord;

      if (processingFilter.applies(currentRecord)) {
        processCommand(currentRecord);
      } else {
        skipRecord();
      }
    }
  }

  /**
   * Be aware this is a transient property which can change anytime, e.g. if a new command is
   * written to the log.
   *
   * @return true if the ProcessingStateMachine has reached the end of the log and nothing is left
   *     to being processed/applied, false otherwise
   */
  public boolean hasReachedEnd() {
    return reachedEnd;
  }

  private void processCommand(final LoggedEvent loggedEvent) {
    // we have to mark ourself has inProcessing to not interfere with readNext calls, which
    // are triggered from commit listener
    inProcessing = true;

    currentProcessingResult = EmptyProcessingResult.INSTANCE;

    metadata.reset();
    loggedEvent.readMetadata(metadata);
    currentStateDescription.set(
        "processing",
        requireNonNull(currentRecord).getPosition(),
        metadata.getIntent(),
        metadata.getValueType());

    final long now = clock.millis();
    if (trace == null && tracer != null && metadata.hasTraceContext()) {
      trace =
          ProcessingTrace.tryStart(
              tracer,
              partition,
              metadata,
              loggedEvent.getPosition(),
              loggedEvent.getKey(),
              now - loggedEvent.getTimestamp());
    }

    try {
      final var value = recordValues.readRecordValue(loggedEvent, metadata.getValueType());
      if (value == null) {
        // only unknown value types have no value, and no processor accepts those
        throw NoSuchProcessorException.forRecord(UnprocessableRecord.of(loggedEvent, metadata));
      }

      // Here we need to get the current time, since we want to calculate
      // how long it took between writing to the dispatcher and processing.
      // In all other cases we should prefer to use the Prometheus Timer API.
      processingMetrics.processingLatency(loggedEvent.getTimestamp(), now);
      processingTimer =
          processingMetrics.startProcessingDurationTimer(
              metadata.getValueType(), metadata.getIntent());

      typedCommand.wrap(loggedEvent, metadata, value);

      zeebeDbTransaction = transactionContext.getCurrentTransaction();
      if (trace != null) {
        trace.startBatch();
      }
      try (final var timer = processingMetrics.startBatchProcessingDurationTimer()) {
        requireNonNull(zeebeDbTransaction).run(() -> batchProcessing(typedCommand));
        processingMetrics.observeCommandCount(processedCommandsCount);
        if (trace != null) {
          trace.batchProcessed(processedCommandsCount);
        }
      }

      finalizeCommandProcessing();
      writeRecords();
    } catch (final RecoverableException recoverableException) {
      // recoverable
      LOG.error(
          ERROR_MESSAGE_PROCESSING_FAILED_RETRY_PROCESSING,
          loggedEvent,
          metadata,
          recoverableException);
      if (trace != null) {
        trace.retry("recoverable exception", recoverableException);
      }
      actor.schedule(
          PROCESSING_RETRY_DELAY, () -> processCommand(requireNonNull(this.currentRecord)));
    } catch (final NoSuchProcessorException noProcessor) {
      if (trace != null) {
        trace.abort(ProcessingTrace.EVENT_PROCESSING_ABORTED, "no processor for record");
        trace = null;
      }
      // it identifies the record itself and is classified by StreamProcessor from its data
      throw noProcessor;
    } catch (final UnrecoverableException unrecoverableException) {
      if (trace != null) {
        trace.abort(ProcessingTrace.EVENT_PROCESSING_ABORTED, "unrecoverable processing error");
        trace = null;
      }
      // StreamProcessor#onFailure logs the failure, so carry the record along for it to report.
      throw new UnrecoverableException(
          ERROR_MESSAGE_PROCESSING_FAILED_UNRECOVERABLE.formatted(loggedEvent, metadata),
          unrecoverableException);
    } catch (final ExceededBatchRecordSizeException exceededBatchRecordSizeException) {
      if (processedCommandsCount > 0) {
        LOG.warn(
            WARN_MESSAGE_BATCH_PROCESSING_RETRY,
            processedCommandsCount,
            maxCommandsInBatch,
            exceededBatchRecordSizeException);
        processingMetrics.countRetry();
        if (trace != null) {
          trace.retry("exceeded batch record size", exceededBatchRecordSizeException);
        }
        onError(exceededBatchRecordSizeException, () -> processCommand(loggedEvent));
      } else {
        if (trace != null) {
          trace.processingFailed(exceededBatchRecordSizeException);
        }
        onError(
            exceededBatchRecordSizeException,
            () -> {
              errorHandlingInTransaction(exceededBatchRecordSizeException);
              writeRecords();
            });
      }
    } catch (final Exception | StackOverflowError e) {
      // the command caused the overflow, so left uncaught it would halt every broker that leads
      // the partition
      if (trace != null) {
        trace.processingFailed(e);
      }
      onError(
          e,
          () -> {
            errorHandlingInTransaction(e);
            writeRecords();
          });
    }
  }

  private @Nullable RecordProcessor findProcessor(final ValueType valueType) {
    return recordProcessors.stream().filter(p -> p.accepts(valueType)).findFirst().orElse(null);
  }

  /**
   * Finalize the command processing, which includes certain clean-up tasks, like mark the command
   * as processed and reset transient processing state, etc.
   *
   * <p>Should be called after processing or error handling is done.
   */
  private void finalizeCommandProcessing() {
    lastProcessedPositionState.markAsProcessed(typedCommand.getPosition());
    processedCommandsCount = 0;
  }

  /**
   * Starts the batch processing with the given initial command and iterates over ProcessingResult
   * and applies all follow-up commands until the command limit is reached or no more follow-up
   * commands are created.
   */
  private void batchProcessing(final TypedRecord<?> initialCommand) {
    // propagate the operation reference from the initial command to the processingResultBuilder to
    // be appended to the followup events
    final var processingResultBuilder = newProcessingResultBuilder(initialCommand);
    var lastProcessingResultSize = 0;

    // It might be that we reached the batch size limit during processing a command.
    // We rolled back the transaction and processing result and retried the processing.
    // We know that we can process until the last processed commands count, which is why we set it
    // as our processing batch limit, in order to handle the commands afterwards as own batch.
    final var currentProcessingBatchLimit =
        processedCommandsCount > 0 ? processedCommandsCount : maxCommandsInBatch;
    processedCommandsCount = 0;
    pendingWrites = new ArrayList<>();
    pendingResponses = Collections.newSetFromMap(new IdentityHashMap<>(2));
    final var pendingCommands = new ArrayDeque<TypedRecord<?>>();
    pendingCommands.addLast(initialCommand);

    while (!pendingCommands.isEmpty() && processedCommandsCount < currentProcessingBatchLimit) {

      final var command = pendingCommands.removeFirst();
      processedCommandInternalOperation = InternalOperationReference.of(command);
      if (LOG.isTraceEnabled()) {
        if (command instanceof final UnwrittenRecord unwrittenRecord) {
          LOG.trace("Processing batched command {}: {}", processedCommandsCount, unwrittenRecord);
        } else {
          LOG.trace("Processing command {}: {}", command.getPosition(), command);
        }
      }

      final var processor = findProcessor(command.getValueType());
      if (processor == null) {
        throw NoSuchProcessorException.forRecord(UnprocessableRecord.of(command));
      }
      currentProcessor = processor;

      currentProcessingResult = currentProcessor.process(command, processingResultBuilder);

      final BatchProcessingStepResult batchProcessingStepResult =
          collectBatchProcessingStepResult(
              currentProcessingResult,
              lastProcessingResultSize,
              // +1 since we already need include the current command in the calculation
              pendingCommands.size() + processedCommandsCount + 1,
              currentProcessingBatchLimit);

      pendingCommands.addAll(batchProcessingStepResult.toProcess());
      pendingWrites.addAll(batchProcessingStepResult.toWrite());
      currentProcessingResult.getProcessingResponse().ifPresent(pendingResponses::add);

      lastProcessingResultSize = currentProcessingResult.getRecordBatch().entries().size();
      processedCommandsCount++;
      processingMetrics.commandsProcessed();
    }
    // We are done with processing, no new writes or responses will be added.
    pendingWrites = Collections.unmodifiableList(pendingWrites);
    pendingResponses = Collections.unmodifiableCollection(pendingResponses);
  }

  /**
   * Collects from the given processing result the commands which should be processed further, and
   * the records which should be written to the log.
   *
   * @param processingResult the processing result of the last processed command
   * @param lastProcessingResultSize the size of the processing result before processing the last
   *     command
   * @param currentBatchSize the current batch size (only commands counted), includes already
   *     processed and pending commands
   * @return the result of the current batch processing step, which contains the next to processed
   *     commands and the records which should be written to the log
   */
  private BatchProcessingStepResult collectBatchProcessingStepResult(
      final ProcessingResult processingResult,
      final int lastProcessingResultSize,
      final int currentBatchSize,
      final int currentProcessingBatchLimit) {

    final var commandsToProcess = new ArrayList<TypedRecord<?>>();
    final var toWriteEntries = new ArrayList<LogAppendEntry>();

    final var entries = processingResult.getRecordBatch().entries();
    // skip the entries of earlier commands, because the result builder is reused
    for (int index = lastProcessingResultSize; index < entries.size(); index++) {
      final var entry = entries.get(index);
      var toWriteEntry = entry;
      final int potentialBatchSize = currentBatchSize + commandsToProcess.size();
      if (entry.recordMetadata().getRecordType() == RecordType.COMMAND
          && potentialBatchSize < currentProcessingBatchLimit
          && !processingResult.shouldProcessInASeparateBatch()
          && !processingResult.isIsolatedCommand(index)) {
        commandsToProcess.add(
            new UnwrittenRecord(
                entry.key(),
                context.getPartitionId(),
                entry.recordValue(),
                entry.recordMetadata()));
        toWriteEntry = LogAppendEntry.ofProcessed(entry);
      }
      toWriteEntries.add(toWriteEntry);
    }

    return new BatchProcessingStepResult(commandsToProcess, toWriteEntries);
  }

  private void onError(final Throwable error, final NextProcessingStep nextStep) {
    onErrorRetries++;
    switchErrorPhase();

    final ActorFuture<Boolean> retryFuture =
        updateStateRetryStrategy.runWithRetry(
            () -> {
              requireNonNull(zeebeDbTransaction).rollback();
              return true;
            },
            abortCondition);

    actor.runOnCompletion(
        retryFuture,
        (bool, throwable) -> {
          if (throwable != null) {
            LOG.error(ERROR_MESSAGE_ROLLBACK_ABORTED, currentRecord, metadata, throwable);
          }
          try {
            if (tryExitOutOfErrorLoop(error)) {
              return;
            }
            nextStep.run();
          } catch (final Exception ex) {
            onError(ex, nextStep);
          }
        });
  }

  private boolean tryExitOutOfErrorLoop(final Throwable error) {
    final var currentRecord = requireNonNull(this.currentRecord);
    final var rejectionReason =
        """
            Expected to process command %d (%s.%s), but caught an exception. Check broker logs \
            (partition %s) for details, or ask your operator to do so."""
            .formatted(
                currentRecord.getKey(),
                metadata.getValueType(),
                metadata.getIntent(),
                context.getPartitionId());
    try {
      // If in error loop and the processing record is a user command
      if (errorHandlingPhase == ErrorHandlingPhase.USER_COMMAND_PROCESSING_ERROR_FAILED) {
        // First try to reject with proper error message
        LOG.debug(ERROR_MESSAGE_HANDLING_PROCESSING_ERROR_FAILED, currentRecord, metadata, error);
        tryRejectingIfUserCommand(rejectionReason);
        return true;
      } else if (errorHandlingPhase == ErrorHandlingPhase.USER_COMMAND_REJECT_FAILED) {
        LOG.warn(ERROR_MESSAGE_HANDLING_PROCESSING_ERROR_FAILED, currentRecord, metadata, error);
        // try to reject with a generic error message
        tryRejectingIfUserCommand(rejectionReason);
        return true;
      }
    } catch (final Exception e) {
      // Unexpected error, so we just fail back to endless loop
      LOG.error(
          "Expected to write rejection for command '{} {}', but failed with unexpected error.",
          currentRecord,
          metadata,
          e);
    }
    return false;
  }

  private void startErrorLoop(final boolean isUserCommand) {
    if (errorHandlingPhase == ErrorHandlingPhase.NO_ERROR) {
      final var nextPhase =
          isUserCommand
              ? ErrorHandlingPhase.USER_COMMAND_PROCESSING_FAILED
              : ErrorHandlingPhase.PROCESSING_FAILED;
      updateErrorHandlingPhase(nextPhase);
    }
  }

  private void switchErrorPhase() {
    final var nextPhase =
        switch (errorHandlingPhase) {
          case NO_ERROR -> ErrorHandlingPhase.NO_ERROR; // First switch is explicit
          case PROCESSING_FAILED -> ErrorHandlingPhase.PROCESSING_ERROR_FAILED;
          case USER_COMMAND_PROCESSING_FAILED ->
              ErrorHandlingPhase.USER_COMMAND_PROCESSING_ERROR_FAILED;
          case USER_COMMAND_PROCESSING_ERROR_FAILED ->
              ErrorHandlingPhase.USER_COMMAND_REJECT_FAILED;
          case ErrorHandlingPhase.USER_COMMAND_REJECT_FAILED ->
              ErrorHandlingPhase.USER_COMMAND_REJECT_SIMPLE_REJECT_FAILED;
          case PROCESSING_ERROR_FAILED, USER_COMMAND_REJECT_SIMPLE_REJECT_FAILED -> {
            LOG.error(
                "Failed to process command '{} {}' retries. Entering endless error loop.",
                currentRecord,
                metadata);
            yield ErrorHandlingPhase.ENDLESS_ERROR_LOOP;
          }
          case ENDLESS_ERROR_LOOP -> ErrorHandlingPhase.ENDLESS_ERROR_LOOP;
        };
    updateErrorHandlingPhase(nextPhase);
  }

  private void tryRejectingIfUserCommand(final String errorMessage) throws Exception {
    final var currentRecord = requireNonNull(this.currentRecord);
    final var rejectionReason = errorMessage != null ? errorMessage : "";
    final ProcessingResultBuilder processingResultBuilder =
        newProcessingResultBuilder(typedCommand);
    final var errorRecord = new ErrorRecord();
    errorRecord.initErrorRecord(
        new CommandRejectionException(rejectionReason), currentRecord.getPosition());
    errorRecord.setStorageOrdinal(StorageOrdinalRelated.NOT_ORDINAL_CONTROLLED);

    final var recordMetadata =
        new RecordMetadata()
            .recordType(RecordType.EVENT)
            .valueType(ValueType.ERROR)
            .intent(ErrorIntent.CREATED)
            .recordVersion(RecordMetadata.DEFAULT_RECORD_VERSION)
            .rejectionType(RejectionType.NULL_VAL)
            .rejectionReason("")
            .operationReference(typedCommand.getOperationReference())
            .batchOperationReference(typedCommand.getBatchOperationReference());
    processingResultBuilder.appendRecord(currentRecord.getKey(), errorRecord, recordMetadata);
    processingResultBuilder.withResponse(
        RecordType.COMMAND_REJECTION,
        typedCommand.getKey(),
        typedCommand.getIntent(),
        errorRecord,
        ValueType.ERROR,
        RejectionType.PROCESSING_ERROR,
        rejectionReason,
        typedCommand.getRequestId(),
        typedCommand.getRequestStreamId());
    currentProcessingResult = processingResultBuilder.build();

    pendingWrites = currentProcessingResult.getRecordBatch().entries();
    pendingResponses = currentProcessingResult.getProcessingResponse().stream().toList();

    zeebeDbTransaction = transactionContext.getCurrentTransaction();
    requireNonNull(zeebeDbTransaction).run(this::finalizeCommandProcessing);
    writeRecords();
  }

  private void errorHandlingInTransaction(final Throwable processingException) throws Exception {
    startErrorLoop(typedCommand.hasRequestMetadata());
    zeebeDbTransaction = transactionContext.getCurrentTransaction();
    zeebeDbTransaction.run(
        () -> {
          final ProcessingResultBuilder processingResultBuilder =
              newProcessingResultBuilder(typedCommand);
          currentProcessingResult =
              requireNonNull(currentProcessor)
                  .onProcessingError(processingException, typedCommand, processingResultBuilder);
          pendingWrites = currentProcessingResult.getRecordBatch().entries();
          pendingResponses = currentProcessingResult.getProcessingResponse().stream().toList();
          // we need to mark the command as processed, even if the processing failed
          // otherwise we might replay the events, which have been written during
          // #onProcessingError again on restart
          finalizeCommandProcessing();
        });
  }

  private ActorFuture<Boolean> writeWithRetryAsync() {
    final var sourceRecordPosition = typedCommand.getPosition();

    final ActorFuture<Boolean> writeFuture;
    if (requireNonNull(currentProcessingResult).isEmpty()) {
      // we skipped the processing entirely; we have no results
      notifySkippedListener(requireNonNull(currentRecord));
      processingMetrics.eventSkipped();
      writeFuture = CompletableActorFuture.completed(true);
    } else if (requireNonNull(pendingWrites).isEmpty()) {
      // we might have nothing to write but likely something to send as response
      // means we will not mark the record as skipped
      writeFuture = CompletableActorFuture.completed(true);
    } else {
      final var currentRecord = requireNonNull(this.currentRecord);
      final var pendingWrites = requireNonNull(this.pendingWrites);
      if (trace != null) {
        trace.startWrite();
      }
      writeFuture =
          writeRetryStrategy.runWithRetry(
              () -> {
                final var writeResult =
                    logStreamWriter.tryWrite(
                        WriteContext.processingResult(typedCommand.getIntent()),
                        pendingWrites,
                        sourceRecordPosition);
                if (writeResult.isRight()) {
                  writtenPosition = writeResult.get();
                  return true;
                }
                final var failure = writeResult.getLeft();
                if (trace != null) {
                  trace.writeRetried(failure);
                }
                if (failure == WriteFailure.INVALID_ARGUMENT) {
                  // deterministic failure, retrying would never succeed - escalate to onError
                  // instead so the regular error handling can reject the command
                  throw new IllegalArgumentException(
                      "Expected to write %d processing results for record '%s %s', but the writer rejected them as invalid"
                          .formatted(pendingWrites.size(), currentRecord, metadata));
                }
                return false;
              },
              abortCondition);
    }
    return writeFuture;
  }

  private void writeRecords() {
    final ActorFuture<Boolean> writeFuture = writeWithRetryAsync();
    actor.runOnCompletion(
        writeFuture,
        (bool, t) -> {
          if (t != null) {
            LOG.error(ERROR_MESSAGE_WRITE_RECORD_ABORTED, currentRecord, metadata, t);
            if (trace != null) {
              trace.endWrite(0, t);
              trace.processingFailed(t);
            }
            onError(
                t,
                () -> {
                  errorHandlingInTransaction(t);
                  writeRecords();
                });
          } else {
            // We write various type of records. The positions are always increasing and
            // incremented by 1 for one record (even in a batch), so we can count the amount
            // of written records via the lastWritten and now written position.
            final var amount = writtenPosition - lastWrittenPosition;
            processingMetrics.recordsWritten(amount);
            if (trace != null) {
              if (Boolean.TRUE.equals(bool)) {
                trace.endWrite(requireNonNull(pendingWrites).size(), null);
              } else {
                trace.abort(
                    ProcessingTrace.EVENT_LEADER_CHANGED, "write aborted before completion");
                trace = null;
              }
            }
            updateState();
          }
        });
  }

  private void updateState() {
    final var zeebeDbTransaction = requireNonNull(this.zeebeDbTransaction);
    final var currentRecord = requireNonNull(this.currentRecord);
    if (trace != null) {
      trace.startUpdateState();
    }
    final ActorFuture<Boolean> retryFuture =
        updateStateRetryStrategy.runWithRetry(
            () -> {
              zeebeDbTransaction.commit();
              lastSuccessfulProcessedRecordPosition = requireNonNull(currentRecord).getPosition();
              processingMetrics.setLastProcessedPosition(lastSuccessfulProcessedRecordPosition);
              lastWrittenPosition = writtenPosition;
              return true;
            },
            abortCondition);

    actor.runOnCompletion(
        retryFuture,
        (bool, throwable) -> {
          if (trace != null) {
            if (throwable != null) {
              trace.endUpdateState(throwable);
              trace.abort(ProcessingTrace.EVENT_PROCESSING_ABORTED, "failed to commit state");
              trace = null;
            } else if (!Boolean.TRUE.equals(bool)) {
              trace.abort(
                  ProcessingTrace.EVENT_LEADER_CHANGED, "state commit aborted before completion");
              trace = null;
            } else {
              trace.endUpdateState(null);
            }
          }
          if (throwable != null) {
            // Log entries were written already, but committing state changes failed with an
            // unexpected error not handled by `updateStateRetryStrategy`. At this point,
            // log and state have diverged, and we need to bail out.
            // This will bubble up to `StreamProcessor#onFailure` and result in a dead partition.
            throw new UncommittedStateException(throwable);
          } else {
            scheduledCommandCache.remove(
                metadata.getIntent(), requireNonNull(currentRecord).getKey());
            registerSideEffects();
            markProcessingCompleted();
            actor.submit(readNextRecordTask);
          }
        });
  }

  private void registerSideEffects() {
    final var processedPosition = requireNonNull(currentRecord).getPosition();
    final var result = requireNonNull(currentProcessingResult);
    var processingTrace = trace;
    if (processingTrace != null) {
      if (result.isEmpty()) {
        processingTrace.finishSkipped();
        processingTrace = null;
      } else {
        processingTrace.awaitCommit();
      }
    }
    final var sideEffectPosition =
        requireNonNull(pendingWrites).isEmpty() ? processedPosition : writtenPosition;
    sideEffectRunner.addSideEffects(
        sideEffectPosition,
        requireNonNull(pendingResponses),
        result.getPostCommitTasks(),
        () -> notifyProcessedListener(processedPosition),
        processingTrace);
    requireNonNull(processingTimer).close();
  }

  private void notifyProcessedListener(final long processedPosition) {
    try {
      streamProcessorListener.onProcessed(processedPosition);
    } catch (final Exception e) {
      LOG.error(NOTIFY_PROCESSED_LISTENER_ERROR_MESSAGE, processedPosition, e);
    }
  }

  private void notifySkippedListener(final LoggedEvent skippedRecord) {
    try {
      streamProcessorListener.onSkipped(skippedRecord);
    } catch (final Exception e) {
      LOG.error(NOTIFY_SKIPPED_LISTENER_ERROR_MESSAGE, skippedRecord, metadata, e);
    }
  }

  public long getLastSuccessfulProcessedRecordPosition() {
    return lastSuccessfulProcessedRecordPosition;
  }

  public long getLastWrittenPosition() {
    return lastWrittenPosition;
  }

  public boolean isMakingProgress() {
    return errorHandlingPhase != ErrorHandlingPhase.ENDLESS_ERROR_LOOP;
  }

  /**
   * How long processing has been continuously stopped because pending side effects filled the
   * queue, or {@link Duration#ZERO} if it currently has room to read more. Lets the stream
   * processor tell a stall that has outlasted a normal commit round trip from the brief, expected
   * waits of healthy operation.
   */
  public Duration getPendingSideEffectsBlockedDuration() {
    return sideEffectRunner.capacityExhaustedDuration();
  }

  public void startProcessing(final LastProcessingPositions lastProcessingPositions) {
    // Replay ends at the end of the log and returns the lastSourceRecordPosition
    // which is equal to the last processed position
    // we need to seek to the next record after that position where the processing should start
    // Be aware on processing we ignore events, so we will process the next command
    final var lastProcessedPosition = lastProcessingPositions.getLastProcessedPosition();
    logStreamReader.seekToNextEvent(lastProcessedPosition);
    if (lastSuccessfulProcessedRecordPosition == StreamProcessor.UNSET_POSITION) {
      lastSuccessfulProcessedRecordPosition = lastProcessedPosition;
    }

    if (lastWrittenPosition == StreamProcessor.UNSET_POSITION) {
      lastWrittenPosition = lastProcessingPositions.getLastWrittenPosition();
    }

    sideEffectRunner.onCommittedPosition(lastProcessingPositions.getLastWrittenPosition());
    actor.submit(readNextRecordTask);
  }

  @Override
  public void close() {
    context.getLogStream().removeCommittedPositionListener(sideEffectRunner);
    if (trace != null) {
      trace.abort(ProcessingTrace.EVENT_LEADER_CHANGED, "leader changed before response");
      trace = null;
    }
    sideEffectRunner.close();
  }

  private void updateErrorHandlingPhase(final ErrorHandlingPhase errorHandlingPhase) {
    if (errorHandlingPhase != ErrorHandlingPhase.NO_ERROR) {
      currentStateDescription.set(
          "in error handling phase " + errorHandlingPhase,
          requireNonNull(currentRecord).getPosition(),
          metadata.getIntent(),
          metadata.getValueType());
    }
    this.errorHandlingPhase = errorHandlingPhase;
    processingMetrics.errorHandlingPhase(errorHandlingPhase);
  }

  private BufferedProcessingResultBuilder newProcessingResultBuilder(final TypedRecord<?> command) {

    final var builder = new BufferedProcessingResultBuilder(logStreamWriter::canWriteEvents);

    builder.appendOperationReferenceToFollowUps(command.getOperationReference());
    builder.appendBatchOperationReferenceToFollowUps(command.getBatchOperationReference());
    processedCommandInternalOperation = InternalOperationReference.of(command);
    builder.appendInternalOperationReferenceToFollowUps(() -> processedCommandInternalOperation);

    // Ensure auth information is forwarded also to all follow-up commands & events
    // e.g. to attribute changes to the right actor in the audit log
    // Keep it after the batch operation reference: follow-ups of a batch operation command keep
    // the full claims only if the reference is already set, because RBAC checks these claims.
    builder.appendAuthInfoToFollowUps(command.getAuthInfo());

    // Ensure agent information is forwarded also to all follow-up commands & events
    // event when they are processed in a separate batch
    // e.g. to have the full agent trail in the audit log
    builder.appendAgentInfoToFollowUps(command.getAgent());

    // Ensure request source is forwarded to all follow-up commands & events
    // so the inbound channel and tool name are visible in the audit log for each record
    builder.appendRequestSourceToFollowUps(
        command.getRequestChannelType(), command.getRequestToolName());

    return builder;
  }

  private record BatchProcessingStepResult(
      List<TypedRecord<?>> toProcess, List<LogAppendEntry> toWrite) {}

  private static final class PreviousRecord {

    private long position;
    private boolean eventOrRejection;
    private boolean present;

    private void set(final long position, final boolean eventOrRejection) {
      this.position = position;
      this.eventOrRejection = eventOrRejection;
      present = true;
    }
  }

  @FunctionalInterface
  private interface NextProcessingStep {
    void run() throws Exception;
  }

  public enum ErrorHandlingPhase {
    NO_ERROR,
    // external commands failed in processRecord
    USER_COMMAND_PROCESSING_FAILED,
    // internal commands and events failed in processRecord
    PROCESSING_FAILED,
    // internal commands and events failed when handling the error from processing failure
    PROCESSING_ERROR_FAILED,
    // external commands failed when handling the error from processing failure
    USER_COMMAND_PROCESSING_ERROR_FAILED,
    // external commands failed when trying to reject with a proper error message
    USER_COMMAND_REJECT_FAILED,
    // external commands failed when trying to reject with a generic error message
    USER_COMMAND_REJECT_SIMPLE_REJECT_FAILED,
    // All attempted error handling failed.
    ENDLESS_ERROR_LOOP
  }

  private final class ReadNextRecordTask implements Runnable {
    @Override
    public void run() {
      tryToReadNextRecord();
    }
  }
}
