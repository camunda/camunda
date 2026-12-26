/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine;

import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.engine.processing.processinstance.CommandBufferingBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.CapabilityAware;
import io.camunda.zeebe.engine.processing.streamprocessor.EngineCapabilityGate;
import io.camunda.zeebe.engine.processing.streamprocessor.EngineCapabilityGateImpl;
import io.camunda.zeebe.engine.processing.streamprocessor.RecordProcessorMap;
import io.camunda.zeebe.engine.processing.streamprocessor.SuspensionBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor.ProcessingError;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessorContextImpl;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessorFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.EventApplier;
import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.immutable.ClusterBehaviorState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.processing.DbBannedInstanceState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.error.ErrorRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ErrorIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceRelatedIntent;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRelated;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.stream.api.ProcessingResult;
import io.camunda.zeebe.stream.api.ProcessingResultBuilder;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.RecordProcessorContext;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.records.ExceededBatchRecordSizeException;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;

public class Engine implements EngineProcessor {

  public static final String ERROR_MESSAGE_BANNED_PI =
      "Expected to process command for process instance with key '%d', but the process instance is banned due to previous errors. The process instance can't be recovered, but it can be cancelled.";
  private static final Logger LOG = Loggers.PROCESS_PROCESSOR_LOGGER;
  private static final String ERROR_MESSAGE_PROCESSOR_NOT_FOUND =
      "Expected to find processor for record '{}', but caught an exception. Skip this record.";
  private static final String ERROR_MESSAGE_PROCESSING_EXCEPTION_OCCURRED =
      "Expected to process record '%s' without errors, but exception occurred with message '%s'.";
  private static final String DEBUG_MESSAGE_PI_KEY_NOT_FOUND =
      "Expected to reject command for banned process instance, but could not extract process instance key from record '{}'. Skipping rejection response.";
  private static final EnumSet<ValueType> SUPPORTED_VALUETYPES =
      EnumSet.range(ValueType.JOB, ValueType.SCALE);

  private EventApplier eventApplier;
  private RecordProcessorMap recordProcessorMap;
  private MutableProcessingState processingState;
  private CommandBufferingBehavior bufferingBehavior;
  private SuspensionBehavior suspensionBehavior;
  private EngineCapabilityGate capabilityGate;

  private final ErrorRecord errorRecord = new ErrorRecord();

  private final ProcessingResultBuilderMutex resultBuilderMutex =
      new ProcessingResultBuilderMutex();

  private Writers writers;
  private final TypedRecordProcessorFactory typedRecordProcessorFactory;
  private final EngineConfiguration config;
  private final EngineSecurityConfig securityConfig;
  private final Function<ClusterBehaviorState, EngineCapabilityGate> capabilityGateFactory;

  public Engine(
      final TypedRecordProcessorFactory typedRecordProcessorFactory,
      final EngineConfiguration config,
      final EngineSecurityConfig securityConfig) {
    this(typedRecordProcessorFactory, config, securityConfig, EngineCapabilityGateImpl::new);
  }

  /**
   * @param capabilityGateFactory creates the gate of the partition from its cluster behavior state;
   *     the other constructor uses the gate of production, a test can supply its own
   */
  public Engine(
      final TypedRecordProcessorFactory typedRecordProcessorFactory,
      final EngineConfiguration config,
      final EngineSecurityConfig securityConfig,
      final Function<ClusterBehaviorState, EngineCapabilityGate> capabilityGateFactory) {
    this.typedRecordProcessorFactory = typedRecordProcessorFactory;
    this.config = config;
    this.securityConfig = securityConfig;
    this.capabilityGateFactory = capabilityGateFactory;
  }

  /**
   * Returns whether scaling is currently in progress. This can be used to determine if certain
   * operations like checkpoint creation should be blocked.
   *
   * @return true if scaling is in progress, false otherwise
   */
  @Override
  public boolean isScalingInProgress() {
    if (processingState == null || processingState.getRoutingState() == null) {
      return false;
    }

    final var routingState = processingState.getRoutingState();
    if (!routingState.isInitialized()) {
      return false;
    }

    // Scaling is in progress if desired partitions differ from current partitions
    final var currentPartitions = routingState.currentPartitions();
    final var desiredPartitions = routingState.desiredPartitions();

    return !currentPartitions.equals(desiredPartitions);
  }

  /**
   * Returns the current partition count from routing information. If routing state is not
   * initialized, returns the fallback partition count.
   *
   * @param fallBackPartitionCount the fallback partition count to use if dynamic routing state is
   *     not initialized
   * @return the current partition count
   */
  @Override
  public int getCurrentPartitionCount(final int fallBackPartitionCount) {
    return RoutingInfo.dynamic(
            processingState.getRoutingState(),
            RoutingInfo.forStaticPartitions(fallBackPartitionCount))
        .partitions()
        .size();
  }

  @Override
  public void init(final RecordProcessorContext recordProcessorContext) {
    eventApplier = new EventAppliers();
    writers = new Writers(resultBuilderMutex, eventApplier);

    final var typedProcessorContext =
        new TypedRecordProcessorContextImpl(
            recordProcessorContext, writers, config, securityConfig, capabilityGateFactory);
    capabilityGate = typedProcessorContext.getCapabilityGate();
    processingState = typedProcessorContext.getProcessingState();
    writers.setKeyValidator(processingState.getKeyGenerator());
    suspensionBehavior = new SuspensionBehavior(processingState);
    final var suspensionMetrics = typedProcessorContext.getSuspensionMetrics();

    ((EventAppliers) eventApplier).registerEventAppliers(processingState);
    final TypedRecordProcessors typedRecordProcessors =
        typedRecordProcessorFactory.createProcessors(typedProcessorContext);
    bufferingBehavior =
        new CommandBufferingBehavior(
            processingState.getKeyGenerator(),
            writers,
            processingState.getElementInstanceState(),
            suspensionMetrics);

    // Replay only rebuilds the state, so the clock is set from the state once replay is done.
    // This listener is added first, so the other listeners already see this clock when they
    // schedule their first tasks.
    final var clock = recordProcessorContext.getClock();
    final var clockState = processingState.getClockState();
    recordProcessorContext.addLifecycleListeners(
        List.of(
            new StreamProcessorLifecycleAware() {
              @Override
              public void onRecovered(final ReadonlyStreamProcessorContext context) {
                clock.applyModification(clockState.getModification());
              }
            }));
    recordProcessorContext.addLifecycleListeners(typedRecordProcessors.getLifecycleListeners());
    recordProcessorMap = typedRecordProcessors.getRecordProcessorMap();
  }

  @Override
  public boolean accepts(final ValueType valueType) {
    return SUPPORTED_VALUETYPES.contains(valueType);
  }

  @Override
  public void replay(final TypedRecord event) {
    eventApplier.applyState(
        event.getKey(), event.getIntent(), event.getValue(), event.getRecordVersion());
  }

  @Override
  public ProcessingResult process(
      final TypedRecord record, final ProcessingResultBuilder processingResultBuilder) {

    try (final var scope = new ProcessingResultBuilderScope(processingResultBuilder)) {
      TypedRecordProcessor<?> currentProcessor = null;

      final var typedCommand = (TypedRecord<?>) record;
      try {
        currentProcessor =
            recordProcessorMap.get(
                typedCommand.getRecordType(),
                typedCommand.getValueType(),
                typedCommand.getIntent().value());
      } catch (final Exception e) {
        LOG.error(ERROR_MESSAGE_PROCESSOR_NOT_FOUND, typedCommand, e);
      }

      // special case handling
      if (currentProcessor == null) {
        return processingResultBuilder.build();
      }
      // the primary gate of the capability of the processor: before anything else touches the
      // command
      if (currentProcessor instanceof final CapabilityAware aware
          && !capabilityGate.isCapabilityEnabled(aware.capability())) {
        rejectInstanceCommand(
            typedCommand,
            String.format(
                CapabilityAware.ERROR_MESSAGE_CAPABILITY_DISABLED,
                typedCommand.getValueType(),
                typedCommand.getIntent(),
                aware.capability()));
        return processingResultBuilder.build();
      }
      if (isBannedCommand(typedCommand)) {
        // Reject commands for banned process instances
        rejectBannedInstanceCommand(typedCommand);
        return processingResultBuilder.build();
      }

      // regular case handling
      if (currentProcessor.shouldProcessResultsInSeparateBatches()) {
        processingResultBuilder.withProcessInASeparateBatch();
      }

      final var suspension = suspensionBehavior.process(typedCommand, currentProcessor);
      switch (suspension.outcome()) {
        case REJECT -> {
          rejectInstanceCommand(typedCommand, suspension.rejectionReason());
        }
        case BUFFER -> {
          bufferingBehavior.bufferCommand(
              typedCommand.getKey(),
              typedCommand.getValueType(),
              typedCommand.getIntent(),
              typedCommand.getValue(),
              suspension.processInstanceKey());
        }
        default -> currentProcessor.processRecord(record, processingResultBuilder);
      }
    }
    return processingResultBuilder.build();
  }

  @Override
  public ProcessingResult onProcessingError(
      final Throwable processingException,
      final TypedRecord record,
      final ProcessingResultBuilder processingResultBuilder) {
    try (final var scope = new ProcessingResultBuilderScope(processingResultBuilder)) {

      final var typedCommand = (TypedRecord<?>) record;
      TypedRecordProcessor<?> processor = null;
      try {
        processor =
            recordProcessorMap.get(
                typedCommand.getRecordType(),
                typedCommand.getValueType(),
                typedCommand.getIntent().value());
      } catch (final Exception e) {
        LOG.error(ERROR_MESSAGE_PROCESSOR_NOT_FOUND, typedCommand, e);
      }

      final var error =
          processor == null
              ? ProcessingError.UNEXPECTED_ERROR
              : processor.tryHandleError(record, processingException);

      if (error == ProcessingError.UNEXPECTED_ERROR) {
        final var errorRecord = getRejectionRecord(record);
        handleUnexpectedError(processingException, errorRecord);
      }
    }
    return processingResultBuilder.build();
  }

  private boolean isBannedCommand(final TypedRecord<?> typedCommand) {
    // There is no ban check needed if the intent is not instance related
    // nor if the intent is to create new instances, which can't be banned yet
    final Intent intent = typedCommand.getIntent();
    final boolean noBanCheckNeeded =
        !(intent instanceof ProcessInstanceRelatedIntent)
            || intent instanceof ProcessInstanceCreationIntent;

    if (noBanCheckNeeded) {
      return false;
    }

    final boolean banned = processingState.getBannedInstanceState().isBanned(typedCommand);

    if (!banned) {
      return false;
    }

    // Commands allowed to be processed on banned instances
    final boolean isAllowedOnBannedInstance =
        intent == ProcessInstanceIntent.CANCEL
            || intent == ProcessInstanceIntent.TERMINATE_ELEMENT
            || intent == ProcessInstanceIntent.CONTINUE_TERMINATING_ELEMENT
            || intent == ProcessInstanceBatchIntent.TERMINATE;

    return !isAllowedOnBannedInstance;
  }

  private void rejectBannedInstanceCommand(final TypedRecord<?> typedCommand) {
    final long processInstanceKey =
        typedCommand.getValue() instanceof ProcessInstanceRelated
            ? ((ProcessInstanceRelated) typedCommand.getValue()).getProcessInstanceKey()
            : -1;
    if (processInstanceKey <= 0) {
      LOG.debug(DEBUG_MESSAGE_PI_KEY_NOT_FOUND, typedCommand);
      return;
    }

    rejectInstanceCommand(typedCommand, String.format(ERROR_MESSAGE_BANNED_PI, processInstanceKey));
  }

  private void rejectInstanceCommand(
      final TypedRecord<?> typedCommand, final String rejectionReason) {
    writers.rejection().appendRejection(typedCommand, RejectionType.INVALID_STATE, rejectionReason);
    writers
        .response()
        .writeRejectedResponseOnCommand(typedCommand, RejectionType.INVALID_STATE, rejectionReason);
  }

  private void handleUnexpectedError(
      final Throwable processingException, final TypedRecord record) {
    final String errorMessage =
        String.format(
            ERROR_MESSAGE_PROCESSING_EXCEPTION_OCCURRED, record, processingException.getMessage());
    LOG.error(errorMessage, processingException);

    if (processingException instanceof ExceededBatchRecordSizeException) {
      // Rejection reason is left empty here. This is because we need to make sure we can write the
      // rejection. The record itself does not exceed the batch record size, but adding a reason
      // could cause it to cross the limit. When this happens the engine would reach an
      // exception-loop.
      writers.rejection().appendRejection(record, RejectionType.EXCEEDED_BATCH_RECORD_SIZE, "");
      writers
          .response()
          .writeRejectedResponseOnCommand(record, RejectionType.EXCEEDED_BATCH_RECORD_SIZE, "");
    } else {
      writers.rejection().appendRejection(record, RejectionType.PROCESSING_ERROR, errorMessage);
      writers
          .response()
          .writeRejectedResponseOnCommand(
              record,
              RejectionType.PROCESSING_ERROR,
              """
              Expected to process command %d (%s.%s) without errors, but unexpected error occurred. \
              Check your broker logs (partition %d), or ask your operator, for more details.\
              """
                  .formatted(
                      record.getKey(),
                      record.getValueType(),
                      record.getIntent(),
                      record.getPartitionId()));
    }
    errorRecord.initErrorRecord(processingException, record.getPosition());

    if (DbBannedInstanceState.shouldBeBanned(record.getIntent())) {
      if (record.getValue() instanceof final ProcessInstanceRelated piRelated) {
        final long processInstanceKey = piRelated.getProcessInstanceKey();
        errorRecord.setProcessInstanceKey(processInstanceKey);
        errorRecord.setStorageOrdinal(resolveStorageOrdinal(piRelated, processInstanceKey));
      } else {
        errorRecord.setStorageOrdinal(StorageOrdinalRelated.NOT_ORDINAL_CONTROLLED);
      }

      writers.state().appendFollowUpEvent(record.getKey(), ErrorIntent.CREATED, errorRecord);
    }
  }

  private int resolveStorageOrdinal(
      final ProcessInstanceRelated piRelated, final long processInstanceKey) {
    final var elementInstance =
        processingState.getElementInstanceState().getInstance(processInstanceKey);
    return elementInstance != null
        ? elementInstance.getValue().getStorageOrdinal()
        : piRelated.getStorageOrdinal();
  }

  /**
   * This method removes redundant information from rejected records in order to avoid the {@link
   * ExceededBatchRecordSizeException} when writing the rejection event.
   *
   * <ul>
   *   <li>Commands of type {@link DeploymentRecord}: for those records the resources information
   *       are not necessary
   * </ul>
   *
   * @param record the record to transform
   * @return the {@link TypedRecord} with only necessary information
   */
  private TypedRecord getRejectionRecord(final TypedRecord record) {
    if (record.getValue() instanceof final DeploymentRecord deploymentRecord) {
      deploymentRecord.resetResources();
    }
    return record;
  }

  private static final class ProcessingResultBuilderMutex
      implements Supplier<ProcessingResultBuilder> {

    private ProcessingResultBuilder resultBuilder;

    private void setResultBuilder(final ProcessingResultBuilder resultBuilder) {
      this.resultBuilder = Objects.requireNonNull(resultBuilder);
    }

    private void unsetResultBuilder() {
      resultBuilder = null;
    }

    @Override
    public ProcessingResultBuilder get() {
      if (resultBuilder == null) {
        throw new IllegalStateException("Attempt to retrieve resultBuilder out of scope.");
      }
      return resultBuilder;
    }
  }

  private final class ProcessingResultBuilderScope implements AutoCloseable {

    private ProcessingResultBuilderScope(final ProcessingResultBuilder processingResultBuilder) {
      resultBuilderMutex.setResultBuilder(processingResultBuilder);
    }

    @Override
    public void close() {
      resultBuilderMutex.unsetResultBuilder();
    }
  }
}
