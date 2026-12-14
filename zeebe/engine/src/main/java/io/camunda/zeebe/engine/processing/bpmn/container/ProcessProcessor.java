/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.container;

import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContainerProcessor;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.bpmn.BpmnProcessingException;
import io.camunda.zeebe.engine.processing.bpmn.behavior.AgentInstanceBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBufferedMessageStartEventBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnCompensationSubscriptionBehaviour;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnEventSubscriptionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnIncidentBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnProcessDeletionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnProcessResultSenderBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateTransitionBehavior;
import io.camunda.zeebe.engine.processing.cases.CaseBehavior;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceResumedWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.immutable.AsyncRequestState;
import io.camunda.zeebe.engine.state.immutable.AsyncRequestState.AsyncRequest;
import io.camunda.zeebe.engine.state.immutable.SuspensionState;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.util.Either;
import java.util.OptionalInt;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ProcessProcessor implements BpmnElementContainerProcessor<ExecutableProcess> {

  private final BpmnStateBehavior stateBehavior;
  private final BpmnStateTransitionBehavior stateTransitionBehavior;
  private final BpmnEventSubscriptionBehavior eventSubscriptionBehavior;
  private final BpmnIncidentBehavior incidentBehavior;
  private final BpmnProcessResultSenderBehavior processResultSenderBehavior;
  private final BpmnBufferedMessageStartEventBehavior bufferedMessageStartEventBehavior;
  private final BpmnCompensationSubscriptionBehaviour compensationSubscriptionBehaviour;
  private final BpmnJobBehavior jobBehavior;
  private final AgentInstanceBehavior agentInstanceBehavior;
  private final BpmnProcessDeletionBehavior processDeletionBehavior;
  private final CaseBehavior caseBehavior;
  private final AsyncRequestState asyncRequestState;
  private final SuspensionState suspensionState;
  private final SuspensionMetrics suspensionMetrics;
  private final ProcessInstanceResumedWriter resumedWriter;

  public ProcessProcessor(
      final BpmnBehaviors bpmnBehaviors,
      final BpmnStateTransitionBehavior stateTransitionBehavior,
      final AsyncRequestState asyncRequestState,
      final SuspensionState suspensionState,
      final SuspensionMetrics suspensionMetrics,
      final StateWriter stateWriter) {
    stateBehavior = bpmnBehaviors.stateBehavior();
    this.stateTransitionBehavior = stateTransitionBehavior;
    eventSubscriptionBehavior = bpmnBehaviors.eventSubscriptionBehavior();
    incidentBehavior = bpmnBehaviors.incidentBehavior();
    processResultSenderBehavior = bpmnBehaviors.processResultSenderBehavior();
    bufferedMessageStartEventBehavior = bpmnBehaviors.bufferedMessageStartEventBehavior();
    compensationSubscriptionBehaviour = bpmnBehaviors.compensationSubscriptionBehaviour();
    jobBehavior = bpmnBehaviors.jobBehavior();
    agentInstanceBehavior = bpmnBehaviors.agentInstanceBehavior();
    processDeletionBehavior = bpmnBehaviors.processDeletionBehavior();
    caseBehavior = bpmnBehaviors.caseBehavior();
    this.asyncRequestState = asyncRequestState;
    this.suspensionState = suspensionState;
    this.suspensionMetrics = suspensionMetrics;
    resumedWriter =
        new ProcessInstanceResumedWriter(
            stateWriter, asyncRequestState, bpmnBehaviors.caseBehavior());
  }

  @Override
  public Class<ExecutableProcess> getType() {
    return ExecutableProcess.class;
  }

  @Override
  public Either<Failure, ?> finalizeActivation(
      final ExecutableProcess element, final BpmnElementContext context) {
    final var activatedContext =
        stateTransitionBehavior.transitionToActivated(context, element.getEventType());
    activateStartEvent(element, activatedContext);
    return SUCCESS;
  }

  @Override
  public Either<Failure, ?> onComplete(
      final ExecutableProcess element, final BpmnElementContext context) {

    eventSubscriptionBehavior.unsubscribeFromEvents(context);
    compensationSubscriptionBehaviour.deleteSubscriptionsOfProcessInstance(context);
    agentInstanceBehavior.completeAgentInstancesOfProcessInstance(element, context);
    return SUCCESS;
  }

  @Override
  public Either<Failure, ?> finalizeCompletion(
      final ExecutableProcess element, final BpmnElementContext context) {

    // we need to send the result before we transition to completed, since the
    // event applier will delete the element instance
    processResultSenderBehavior.sendResult(context);

    final var droppedCommands = writeResumedIfStillResuming(context);
    final var result =
        transitionTo(
            element,
            context,
            completing -> stateTransitionBehavior.transitionToCompleted(element, completing));

    droppedCommands.ifPresent(count -> recordResumed(context.getElementInstanceKey(), count));
    // a SUSPENDING instance whose walk never reached SUSPENDED leaves a sample behind; discard it
    // so it doesn't stay in the map forever
    suspensionMetrics.discardDurations(context.getElementInstanceKey());
    return result;
  }

  @Override
  public TransitionOutcome onTerminate(
      final ExecutableProcess element, final BpmnElementContext context) {
    if (element.hasExecutionListeners()) {
      jobBehavior.cancelJob(context);
    }

    eventSubscriptionBehavior.unsubscribeFromEvents(context);
    incidentBehavior.resolveIncidents(context);
    compensationSubscriptionBehaviour.deleteSubscriptionsOfProcessInstance(context);

    final var noActiveChildInstances = stateTransitionBehavior.terminateChildInstances(context);
    return noActiveChildInstances ? TransitionOutcome.CONTINUE : TransitionOutcome.AWAIT;
  }

  @Override
  public void finalizeTermination(
      final ExecutableProcess element, final BpmnElementContext terminationContext) {
    final long piKey = terminationContext.getElementInstanceKey();
    final var resumeDroppedCommands = writeResumedIfStillResuming(terminationContext);

    // capture suspension state before finalization — the applier clears it
    final boolean wasSuspended = suspensionState.getSuspensionState(piKey) != null;
    final int droppedCommands = wasSuspended ? suspensionState.countBufferedCommands(piKey) : 0;

    agentInstanceBehavior.completeAgentInstancesOfProcessInstance(element, terminationContext);
    processResultSenderBehavior.closeAwaitingRequest(terminationContext);
    transitionTo(
        element,
        terminationContext,
        context ->
            Either.right(
                stateTransitionBehavior.transitionToTerminated(
                    context, element.getEventType(), getAsyncRequest(context))));

    // metrics after all writes
    resumeDroppedCommands.ifPresent(count -> recordResumed(piKey, count));
    if (droppedCommands > 0) {
      suspensionMetrics.commandsDropped(droppedCommands);
    }
    suspensionMetrics.discardDurations(piKey);
  }

  /**
   * Writes {@code RESUMED} if the instance ends while {@code RESUMING}. The rest of the resume
   * chain is then rejected, so without this no record would mark the resume as finished (e.g. for
   * batch resume items).
   *
   * @return the number of buffered commands dropped with the marker, or empty if not resuming
   */
  private OptionalInt writeResumedIfStillResuming(final BpmnElementContext context) {
    final long piKey = context.getElementInstanceKey();
    if (suspensionState.getSuspensionState(piKey) != SuspensionState.State.RESUMING) {
      return OptionalInt.empty();
    }

    final int droppedCommands = suspensionState.countBufferedCommands(piKey);
    resumedWriter.writeResumed(piKey, context.getRecordValue());
    return OptionalInt.of(droppedCommands);
  }

  /** Called after all writes, so a failed batch does not leave the metrics updated. */
  private void recordResumed(final long piKey, final int droppedCommands) {
    if (droppedCommands > 0) {
      suspensionMetrics.commandsDropped(droppedCommands);
    }
    suspensionMetrics.stopResumeDuration(piKey);
    suspensionMetrics.instanceResumed();
  }

  private AsyncRequest getAsyncRequest(final BpmnElementContext context) {
    return asyncRequestState
        .findRequest(
            context.getElementInstanceKey(),
            ValueType.PROCESS_INSTANCE,
            ProcessInstanceIntent.CANCEL)
        .orElse(null);
  }

  private void activateStartEvent(
      final ExecutableProcess element, final BpmnElementContext activated) {
    if (element.hasMessageStartEvent()
        || element.hasTimerStartEvent()
        || element.hasSignalStartEvent()
        || element.hasConditionalStartEvent()) {
      eventSubscriptionBehavior
          .findEventTriggerForStartEvent(
              activated.getProcessDefinitionKey(), activated.getProcessInstanceKey())
          .ifPresentOrElse(
              eventTrigger ->
                  eventSubscriptionBehavior.activateTriggeredStartEvent(activated, eventTrigger),
              () -> activateNoneStartEvent(element, activated));
    } else {
      activateNoneStartEvent(element, activated);
    }
  }

  private void activateNoneStartEvent(
      final ExecutableProcess element, final BpmnElementContext context) {
    final var noneStartEvent = element.getNoneStartEvent();
    if (noneStartEvent == null) {
      throw new BpmnProcessingException(
          context, "Expected to activate the none start event of the process but not found.");
    }

    stateTransitionBehavior.activateChildInstance(context, noneStartEvent);
  }

  @Override
  public void afterExecutionPathCompleted(
      final ExecutableProcess element,
      final BpmnElementContext flowScopeContext,
      final BpmnElementContext childContext,
      final Boolean satisfiesCompletionCondition) {

    if (stateBehavior.canBeCompleted(childContext)) {
      stateTransitionBehavior.completeElement(flowScopeContext);
    }
  }

  @Override
  public void onChildTerminated(
      final ExecutableProcess element,
      final BpmnElementContext flowScopeContext,
      final BpmnElementContext childContext) {
    final var flowScopeInstance = stateBehavior.getElementInstance(flowScopeContext);

    if (stateBehavior.isInterrupted(flowScopeContext)) {
      final boolean interruptedByTerminateEndEvent =
          stateBehavior.isInterruptedByTerminateEndEvent(flowScopeContext, flowScopeInstance);

      if (interruptedByTerminateEndEvent && stateBehavior.canBeTerminated(childContext)) {
        // the child element instances were terminated by a terminate end event in the process
        stateTransitionBehavior.completeElement(flowScopeContext);
      } else {
        // an interrupting event subprocess was triggered
        eventSubscriptionBehavior
            .findEventTrigger(flowScopeContext)
            .ifPresent(
                eventTrigger ->
                    eventSubscriptionBehavior.activateTriggeredEvent(
                        flowScopeContext.getElementInstanceKey(),
                        flowScopeContext.getElementInstanceKey(),
                        eventTrigger,
                        flowScopeContext));
      }
    } else if (stateBehavior.canBeTerminated(childContext) && flowScopeInstance.isTerminating()) {
      // the process instance was canceled or interrupted by a parent process instance
      if (!element.hasCancelExecutionListeners()) {
        // Stay backwards compatible during a rolling upgrade: only emit the
        // CONTINUE_TERMINATING_ELEMENT command when the process actually defines
        // cancel listeners. Processes without cancel listeners must produce the
        // same record stream as previous broker versions, so a leader change from
        // a newer to an older broker mid-upgrade does terminate a process instance correctly.
        finalizeTermination(element, flowScopeContext);
      } else {
        stateTransitionBehavior.continueTerminating(flowScopeContext);
      }
    }
  }

  private Either<Failure, ?> transitionTo(
      final ExecutableProcess element,
      final BpmnElementContext context,
      final Function<BpmnElementContext, Either<Failure, BpmnElementContext>> transitionOperation) {

    final var postTransitionAction = getPostTransitionAction(element, context);
    return transitionOperation
        .apply(context)
        .thenDo(postTransitionAction)
        .thenDo(
            ended -> caseBehavior.endCaseIfExists(ended.getProcessInstanceKey(), ended.getIntent()))
        // once the instance is removed, finalize the definition's deletion if it was draining
        .thenDo(processDeletionBehavior::finalizeDeletionIfDraining);
  }

  private Consumer<BpmnElementContext> getPostTransitionAction(
      final ExecutableProcess processElement, final BpmnElementContext context) {

    // fetch the data before the element instance is removed while performing the transition
    final var parentProcessInstanceKey = context.getParentProcessInstanceKey();
    if (parentProcessInstanceKey > 0) {
      // the process was created by a call activity
      final var parentInstanceContext = stateBehavior.getParentElementInstanceContext(context);

      return postTransitionContext -> {
        if (postTransitionContext.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETED) {
          stateTransitionBehavior.onCalledProcessCompleted(
              postTransitionContext, parentInstanceContext);
        } else {
          stateTransitionBehavior.onCalledProcessTerminated(
              postTransitionContext, parentInstanceContext);
        }
      };

    } else if (processElement.hasMessageStartEvent()
        || bufferedMessageStartEventBehavior.shouldRedriveBlockedBusinessIdOnCompletion(context)) {
      // The process might be created by a message (but not by a call activity), or it may simply
      // hold a Business ID that is blocking a buffered message-start of the same bpmnProcessId.
      // Capture the holder's correlation key and businessId now, before the completion transition
      // removes them; after the transition both are re-driven to pick up any message buffered
      // behind the freed correlation-key lock and/or the freed Business ID (ADR 0002 D5).
      //
      // The Business ID arm fires even when this instance's own process has no message start event:
      // a none-start instance (e.g. CreateProcessInstance) or an older version can hold the
      // Business ID that blocks a message-start owned by the latest version. The re-drive resolves
      // the latest version, so it correctly finds (or finds nothing) regardless of the holder's own
      // version.
      final var processInstanceKey = context.getProcessInstanceKey();
      final var correlationKey =
          bufferedMessageStartEventBehavior.findCorrelationKey(context).orElse(null);
      final var businessId = context.getBusinessId();

      return postTransitionContext -> {
        bufferedMessageStartEventBehavior.correlateNextBufferedMessagesOnCompletion(
            postTransitionContext, correlationKey, businessId);
        // If this instance is a cross-partition message-start holder, push its completion to P_K so
        // the correlation-key lock there is freed without waiting for a poll (a no-op point read
        // for every non-holder instance).
        bufferedMessageStartEventBehavior.pushCrossPartitionHolderCompletion(processInstanceKey);
      };

    } else {
      // A plain root instance still has to push its completion when it is a cross-partition
      // message-start holder whose current version lost the message start event through migration:
      // the release must key off the origin entry captured at creation, not this version's context.
      final var processInstanceKey = context.getProcessInstanceKey();
      return postTransitionContext ->
          bufferedMessageStartEventBehavior.pushCrossPartitionHolderCompletion(processInstanceKey);
    }
  }
}
