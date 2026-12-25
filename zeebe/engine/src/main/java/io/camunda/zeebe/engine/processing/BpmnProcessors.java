/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.metrics.ProcessEngineMetrics;
import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.processing.adhocsubprocess.AdHocSubProcessInstructionActivateProcessor;
import io.camunda.zeebe.engine.processing.adhocsubprocess.AdHocSubProcessInstructionCompleteProcessor;
import io.camunda.zeebe.engine.processing.bpmn.BpmnStreamProcessor;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobActivationBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnLoopDetectionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateTransitionBehavior;
import io.camunda.zeebe.engine.processing.cases.CaseBehavior;
import io.camunda.zeebe.engine.processing.conditional.ConditionalSubscriptionTriggerProcessor;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.identity.authorization.CslAuthorizationCheck;
import io.camunda.zeebe.engine.processing.message.PendingProcessMessageSubscriptionCheckScheduler;
import io.camunda.zeebe.engine.processing.message.ProcessMessageSubscriptionCorrelateProcessor;
import io.camunda.zeebe.engine.processing.message.ProcessMessageSubscriptionCreateProcessor;
import io.camunda.zeebe.engine.processing.message.ProcessMessageSubscriptionDeleteProcessor;
import io.camunda.zeebe.engine.processing.message.command.SubscriptionCommandSender;
import io.camunda.zeebe.engine.processing.processinstance.BufferedCommandDrainProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ElementInstanceWalkSuspendProcessor;
import io.camunda.zeebe.engine.processing.processinstance.JobSuspensionVisitor;
import io.camunda.zeebe.engine.processing.processinstance.MessageSubscriptionSuspensionVisitor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceBatchActivateProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceBatchTerminateProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceBusinessIdAssignProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCancelProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCompleteResumingProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCreationCreateProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCreationCreateWithAwaitingResultProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCreationHelper;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceMigrationMigrateProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceModificationModifyProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceResumeJobsProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceResumeProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceResumeUserTasksProcessor;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceSuspendProcessor;
import io.camunda.zeebe.engine.processing.processinstance.UserTaskSuspensionVisitor;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalProvider;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.processing.timer.DueDateTimerCheckScheduler;
import io.camunda.zeebe.engine.processing.timer.TimerCancelProcessor;
import io.camunda.zeebe.engine.processing.timer.TimerTriggerProcessor;
import io.camunda.zeebe.engine.processing.variable.VariableDocumentUpdateProcessor;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.engine.state.message.TransientPendingSubscriptionState;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessMessageSubscriptionState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.mutable.MutableUserTaskState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AdHocSubProcessInstructionIntent;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.ConditionalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ElementInstanceWalkIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBusinessIdIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceMigrationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceModificationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.intent.VariableDocumentIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

public final class BpmnProcessors {

  public static TypedRecordProcessor<ProcessInstanceRecord> addBpmnStreamProcessor(
      final MutableProcessingState processingState,
      final Supplier<ScheduledTaskState> scheduledTaskState,
      final BpmnBehaviors bpmnBehaviors,
      final TypedRecordProcessors typedRecordProcessors,
      final SubscriptionCommandSender subscriptionCommandSender,
      final DueDateTimerCheckScheduler timerChecker,
      final Writers writers,
      final CommandDistributionBehavior commandDistributionBehavior,
      final int partitionId,
      final RoutingInfo routingInfo,
      final InstantSource clock,
      final EngineConfiguration config,
      final StorageOrdinalProvider storageOrdinalProvider,
      final AsyncRequestBehavior asyncRequestBehavior,
      final CslAuthorizationCheck cslCheck,
      final TransientPendingSubscriptionState transientProcessMessageSubscriptionState,
      final ProcessEngineMetrics processEngineMetrics,
      final SuspensionMetrics suspensionMetrics) {
    final MutableProcessMessageSubscriptionState subscriptionState =
        processingState.getProcessMessageSubscriptionState();
    final var keyGenerator = processingState.getKeyGenerator();

    addProcessInstanceCommandProcessor(
        writers,
        typedRecordProcessors,
        processingState,
        asyncRequestBehavior,
        cslCheck,
        bpmnBehaviors.jobActivationBehavior(),
        subscriptionCommandSender,
        transientProcessMessageSubscriptionState,
        clock,
        suspensionMetrics,
        keyGenerator,
        bpmnBehaviors.caseBehavior());
    addBufferedCommandProcessor(writers, typedRecordProcessors, processingState, suspensionMetrics);

    final var bpmnStreamProcessor =
        new BpmnStreamProcessor(
            bpmnBehaviors,
            processingState,
            writers,
            processEngineMetrics,
            config,
            processingState.getSuspensionState(),
            suspensionMetrics);
    addBpmnStepProcessor(typedRecordProcessors, bpmnStreamProcessor);

    addMessageStreamProcessors(
        typedRecordProcessors,
        subscriptionState,
        subscriptionCommandSender,
        bpmnBehaviors,
        processingState,
        scheduledTaskState,
        writers,
        clock,
        transientProcessMessageSubscriptionState,
        suspensionMetrics);
    addTimerStreamProcessors(
        typedRecordProcessors, timerChecker, processingState, bpmnBehaviors, writers, clock);
    addConditionalStreamProcessors(typedRecordProcessors, processingState, bpmnBehaviors, writers);
    addVariableDocumentStreamProcessors(
        typedRecordProcessors,
        bpmnBehaviors,
        processingState,
        keyGenerator,
        writers,
        processingState.getUserTaskState(),
        asyncRequestBehavior,
        cslCheck);
    addProcessInstanceCreationStreamProcessors(
        typedRecordProcessors,
        processingState,
        writers,
        bpmnBehaviors,
        storageOrdinalProvider,
        processEngineMetrics,
        config,
        cslCheck);
    addProcessInstanceModificationStreamProcessors(
        typedRecordProcessors,
        processingState,
        writers,
        bpmnBehaviors,
        bpmnStreamProcessor.stateTransitionBehavior(),
        cslCheck);
    addProcessInstanceMigrationStreamProcessors(
        typedRecordProcessors,
        processingState,
        writers,
        bpmnBehaviors,
        commandDistributionBehavior,
        partitionId,
        routingInfo,
        cslCheck,
        keyGenerator);
    addProcessInstanceBusinessIdStreamProcessors(
        typedRecordProcessors, processingState, writers, bpmnBehaviors, cslCheck, config);
    addProcessInstanceBatchStreamProcessors(
        typedRecordProcessors, processingState, writers, bpmnBehaviors.loopDetectionBehavior());
    addAdHocSubProcessActivityStreamProcessors(
        typedRecordProcessors, processingState, writers, cslCheck, bpmnBehaviors);

    return bpmnStreamProcessor;
  }

  private static void addConditionalStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final MutableProcessingState processingState,
      final BpmnBehaviors bpmnBehaviors,
      final Writers writers) {
    typedRecordProcessors.onCommand(
        ValueType.CONDITIONAL_SUBSCRIPTION,
        ConditionalSubscriptionIntent.TRIGGER,
        new ConditionalSubscriptionTriggerProcessor(processingState, bpmnBehaviors, writers));
  }

  private static void addProcessInstanceCommandProcessor(
      final Writers writers,
      final TypedRecordProcessors typedRecordProcessors,
      final ProcessingState processingState,
      final AsyncRequestBehavior asyncRequestBehavior,
      final CslAuthorizationCheck cslCheck,
      final BpmnJobActivationBehavior jobActivationBehavior,
      final SubscriptionCommandSender subscriptionCommandSender,
      final TransientPendingSubscriptionState transientProcessMessageSubscriptionState,
      final InstantSource clock,
      final SuspensionMetrics suspensionMetrics,
      final KeyGenerator keyGenerator,
      final CaseBehavior caseBehavior) {
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE,
        ProcessInstanceIntent.CANCEL,
        new ProcessInstanceCancelProcessor(
            processingState, writers, asyncRequestBehavior, cslCheck));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE,
        ProcessInstanceIntent.RESUME,
        new ProcessInstanceResumeProcessor(
            processingState, writers, asyncRequestBehavior, cslCheck, suspensionMetrics));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE,
        ProcessInstanceIntent.RESUME_JOBS,
        new ProcessInstanceResumeJobsProcessor(
            processingState, writers, jobActivationBehavior, suspensionMetrics));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE,
        ProcessInstanceIntent.RESUME_USER_TASKS,
        new ProcessInstanceResumeUserTasksProcessor(processingState, writers, suspensionMetrics));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE,
        ProcessInstanceIntent.COMPLETE_RESUMING,
        new ProcessInstanceCompleteResumingProcessor(
            processingState.getElementInstanceState(),
            processingState.getSuspensionState(),
            processingState.getAsyncRequestState(),
            writers,
            suspensionMetrics,
            caseBehavior));
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE,
        ProcessInstanceIntent.SUSPEND,
        new ProcessInstanceSuspendProcessor(processingState, writers, cslCheck, suspensionMetrics));
    final var suspensionVisitors =
        List.of(
            new UserTaskSuspensionVisitor(
                writers.state(), processingState.getUserTaskState(), suspensionMetrics),
            new JobSuspensionVisitor(
                writers.state(), processingState.getJobState(), suspensionMetrics),
            new MessageSubscriptionSuspensionVisitor(
                writers.state(),
                writers.sideEffect(),
                processingState.getProcessMessageSubscriptionState(),
                subscriptionCommandSender,
                transientProcessMessageSubscriptionState,
                clock));
    typedRecordProcessors.onCommand(
        ValueType.ELEMENT_INSTANCE_WALK,
        ElementInstanceWalkIntent.SUSPEND,
        new ElementInstanceWalkSuspendProcessor(
            writers,
            processingState.getElementInstanceState(),
            processingState.getSuspensionState(),
            suspensionVisitors,
            suspensionMetrics,
            caseBehavior));
  }

  private static void addBufferedCommandProcessor(
      final Writers writers,
      final TypedRecordProcessors typedRecordProcessors,
      final ProcessingState processingState,
      final SuspensionMetrics suspensionMetrics) {
    typedRecordProcessors.onCommand(
        ValueType.BUFFERED_COMMAND,
        BufferedCommandIntent.DRAIN,
        new BufferedCommandDrainProcessor(processingState, writers, suspensionMetrics));
  }

  private static void addBpmnStepProcessor(
      final TypedRecordProcessors typedRecordProcessors,
      final BpmnStreamProcessor bpmnStepProcessor) {

    Arrays.stream(ProcessInstanceIntent.values())
        .filter(ProcessInstanceIntent::isBpmnElementCommand)
        .forEach(
            intent ->
                typedRecordProcessors.onCommand(
                    ValueType.PROCESS_INSTANCE, intent, bpmnStepProcessor));
  }

  private static void addMessageStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final MutableProcessMessageSubscriptionState subscriptionState,
      final SubscriptionCommandSender subscriptionCommandSender,
      final BpmnBehaviors bpmnBehaviors,
      final MutableProcessingState processingState,
      final Supplier<ScheduledTaskState> scheduledTaskState,
      final Writers writers,
      final InstantSource clock,
      final TransientPendingSubscriptionState transientProcessMessageSubscriptionState,
      final SuspensionMetrics suspensionMetrics) {
    // One CreateProcessor instance handles both CREATE (the create acknowledgement) and REOPEN (a
    // manifest re-subscribe drained from the suspend/resume buffer); it branches on the intent.
    final var createProcessor =
        new ProcessMessageSubscriptionCreateProcessor(
            processingState.getProcessMessageSubscriptionState(),
            processingState.getSuspensionState(),
            subscriptionCommandSender,
            writers,
            transientProcessMessageSubscriptionState,
            clock);
    typedRecordProcessors
        .onCommand(
            ValueType.PROCESS_MESSAGE_SUBSCRIPTION,
            ProcessMessageSubscriptionIntent.CREATE,
            createProcessor)
        .onCommand(
            ValueType.PROCESS_MESSAGE_SUBSCRIPTION,
            ProcessMessageSubscriptionIntent.REOPEN,
            createProcessor)
        .onCommand(
            ValueType.PROCESS_MESSAGE_SUBSCRIPTION,
            ProcessMessageSubscriptionIntent.CORRELATE,
            new ProcessMessageSubscriptionCorrelateProcessor(
                subscriptionState,
                subscriptionCommandSender,
                processingState,
                bpmnBehaviors,
                writers,
                transientProcessMessageSubscriptionState,
                clock))
        .onCommand(
            ValueType.PROCESS_MESSAGE_SUBSCRIPTION,
            ProcessMessageSubscriptionIntent.DELETE,
            new ProcessMessageSubscriptionDeleteProcessor(
                subscriptionState,
                processingState.getSuspensionState(),
                writers,
                transientProcessMessageSubscriptionState,
                processingState.getKeyGenerator(),
                suspensionMetrics))
        .withListener(
            new PendingProcessMessageSubscriptionCheckScheduler(
                subscriptionCommandSender,
                scheduledTaskState.get().getPendingProcessMessageSubscriptionState(),
                clock));
  }

  private static void addTimerStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final DueDateTimerCheckScheduler timerChecker,
      final MutableProcessingState processingState,
      final BpmnBehaviors bpmnBehaviors,
      final Writers writers,
      final InstantSource clock) {
    typedRecordProcessors
        .onCommand(
            ValueType.TIMER,
            TimerIntent.TRIGGER,
            new TimerTriggerProcessor(processingState, bpmnBehaviors, writers, timerChecker, clock))
        .onCommand(
            ValueType.TIMER,
            TimerIntent.CANCEL,
            new TimerCancelProcessor(
                processingState.getTimerState(), writers.state(), writers.rejection()))
        .withListener(timerChecker);
  }

  private static void addVariableDocumentStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final BpmnBehaviors bpmnBehaviors,
      final ProcessingState processingState,
      final KeyGenerator keyGenerator,
      final Writers writers,
      final MutableUserTaskState userTaskState,
      final AsyncRequestBehavior asyncRequestBehavior,
      final CslAuthorizationCheck cslCheck) {
    typedRecordProcessors.onCommand(
        ValueType.VARIABLE_DOCUMENT,
        VariableDocumentIntent.UPDATE,
        new VariableDocumentUpdateProcessor(
            processingState,
            keyGenerator,
            bpmnBehaviors,
            writers,
            userTaskState,
            asyncRequestBehavior,
            cslCheck));
  }

  private static void addProcessInstanceCreationStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final MutableProcessingState processingState,
      final Writers writers,
      final BpmnBehaviors bpmnBehaviors,
      final StorageOrdinalProvider storageOrdinalProvider,
      final ProcessEngineMetrics metrics,
      final EngineConfiguration config,
      final CslAuthorizationCheck cslCheck) {
    final MutableElementInstanceState elementInstanceState =
        processingState.getElementInstanceState();
    final KeyGenerator keyGenerator = processingState.getKeyGenerator();

    final var processInstanceCreationHelper =
        new ProcessInstanceCreationHelper(
            processingState.getProcessState(),
            elementInstanceState,
            processingState.getBannedInstanceState(),
            cslCheck,
            bpmnBehaviors,
            storageOrdinalProvider,
            config.isBusinessIdUniquenessEnabled());
    final var createProcessor =
        new ProcessInstanceCreationCreateProcessor(
            keyGenerator,
            writers,
            metrics,
            processInstanceCreationHelper,
            bpmnBehaviors.caseBehavior());
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE_CREATION, ProcessInstanceCreationIntent.CREATE, createProcessor);

    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE_CREATION,
        ProcessInstanceCreationIntent.CREATE_WITH_AWAITING_RESULT,
        new ProcessInstanceCreationCreateWithAwaitingResultProcessor(
            keyGenerator,
            writers,
            metrics,
            processInstanceCreationHelper,
            bpmnBehaviors.caseBehavior(),
            elementInstanceState));
  }

  private static void addProcessInstanceModificationStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final ProcessingState processingState,
      final Writers writers,
      final BpmnBehaviors bpmnBehaviors,
      final BpmnStateTransitionBehavior stateTransitionBehavior,
      final CslAuthorizationCheck cslCheck) {
    final var modificationProcessor =
        new ProcessInstanceModificationModifyProcessor(
            writers,
            processingState.getElementInstanceState(),
            processingState.getProcessState(),
            processingState.getAsyncRequestState(),
            bpmnBehaviors,
            stateTransitionBehavior,
            cslCheck);
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE_MODIFICATION,
        ProcessInstanceModificationIntent.MODIFY,
        modificationProcessor);
  }

  private static void addProcessInstanceMigrationStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final ProcessingState processingState,
      final Writers writers,
      final BpmnBehaviors bpmnBehaviors,
      final CommandDistributionBehavior commandDistributionBehavior,
      final int partitionId,
      final RoutingInfo routingInfo,
      final CslAuthorizationCheck cslCheck,
      final KeyGenerator keyGenerator) {
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE_MIGRATION,
        ProcessInstanceMigrationIntent.MIGRATE,
        new ProcessInstanceMigrationMigrateProcessor(
            writers,
            processingState,
            bpmnBehaviors,
            commandDistributionBehavior,
            partitionId,
            routingInfo,
            cslCheck,
            keyGenerator));
  }

  private static void addProcessInstanceBusinessIdStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final ProcessingState processingState,
      final Writers writers,
      final BpmnBehaviors bpmnBehaviors,
      final CslAuthorizationCheck cslCheck,
      final EngineConfiguration config) {
    typedRecordProcessors.onCommand(
        ValueType.PROCESS_INSTANCE_BUSINESS_ID,
        ProcessInstanceBusinessIdIntent.ASSIGN,
        new ProcessInstanceBusinessIdAssignProcessor(
            writers,
            processingState,
            bpmnBehaviors.caseBehavior(),
            cslCheck,
            config.isBusinessIdUniquenessEnabled()));
  }

  private static void addProcessInstanceBatchStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final MutableProcessingState processingState,
      final Writers writers,
      final BpmnLoopDetectionBehavior loopDetectionBehavior) {
    typedRecordProcessors
        .onCommand(
            ValueType.PROCESS_INSTANCE_BATCH,
            ProcessInstanceBatchIntent.TERMINATE,
            new ProcessInstanceBatchTerminateProcessor(
                writers,
                processingState.getKeyGenerator(),
                processingState.getElementInstanceState()))
        .onCommand(
            ValueType.PROCESS_INSTANCE_BATCH,
            ProcessInstanceBatchIntent.ACTIVATE,
            new ProcessInstanceBatchActivateProcessor(
                writers,
                processingState.getKeyGenerator(),
                processingState.getElementInstanceState(),
                processingState.getProcessState(),
                loopDetectionBehavior));
  }

  private static void addAdHocSubProcessActivityStreamProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final MutableProcessingState processingState,
      final Writers writers,
      final CslAuthorizationCheck cslCheck,
      final BpmnBehaviors bpmnBehaviors) {
    typedRecordProcessors.onCommand(
        ValueType.AD_HOC_SUB_PROCESS_INSTRUCTION,
        AdHocSubProcessInstructionIntent.ACTIVATE,
        new AdHocSubProcessInstructionActivateProcessor(
            writers, processingState, cslCheck, bpmnBehaviors));
    typedRecordProcessors.onCommand(
        ValueType.AD_HOC_SUB_PROCESS_INSTRUCTION,
        AdHocSubProcessInstructionIntent.COMPLETE,
        new AdHocSubProcessInstructionCompleteProcessor(writers, processingState, bpmnBehaviors));
  }
}
