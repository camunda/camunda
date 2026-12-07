/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.task;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.bpmn.BpmnProcessingException;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnCompensationSubscriptionBehaviour;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnEventSubscriptionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnIncidentBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateTransitionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnUserTaskBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnUserTaskBehavior.UserTaskProperties;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnVariableMappingBehavior;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableUserTask;
import io.camunda.zeebe.engine.state.immutable.UserTaskState.LifecycleState;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeTaskListenerEventType;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.util.Either;
import java.util.Collections;
import java.util.Optional;
import org.apache.commons.lang3.StringUtils;

public final class UserTaskProcessor extends JobWorkerTaskSupportingProcessor<ExecutableUserTask> {

  private final BpmnIncidentBehavior incidentBehavior;
  private final BpmnStateTransitionBehavior stateTransitionBehavior;
  private final BpmnVariableMappingBehavior variableMappingBehavior;
  private final BpmnEventSubscriptionBehavior eventSubscriptionBehavior;
  private final BpmnUserTaskBehavior userTaskBehavior;
  private final BpmnStateBehavior stateBehavior;
  private final BpmnCompensationSubscriptionBehaviour compensationSubscriptionBehaviour;
  private final BpmnJobBehavior jobBehavior;

  public UserTaskProcessor(
      final BpmnBehaviors bpmnBehaviors,
      final BpmnStateTransitionBehavior stateTransitionBehavior) {
    super(bpmnBehaviors, stateTransitionBehavior);
    eventSubscriptionBehavior = bpmnBehaviors.eventSubscriptionBehavior();
    incidentBehavior = bpmnBehaviors.incidentBehavior();
    this.stateTransitionBehavior = stateTransitionBehavior;
    variableMappingBehavior = bpmnBehaviors.variableMappingBehavior();
    userTaskBehavior = bpmnBehaviors.userTaskBehavior();
    stateBehavior = bpmnBehaviors.stateBehavior();
    compensationSubscriptionBehaviour = bpmnBehaviors.compensationSubscriptionBehaviour();
    jobBehavior = bpmnBehaviors.jobBehavior();
  }

  @Override
  public Class<ExecutableUserTask> getType() {
    return ExecutableUserTask.class;
  }

  @Override
  protected boolean isJobBehavior(
      final ExecutableUserTask element, final BpmnElementContext context) {
    if (element.getUserTaskProperties() != null) {
      return false;
    }
    if (element.getJobWorkerProperties() == null) {
      throw new BpmnProcessingException(
          context, "Expected to process user task, but could not determine processing behavior");
    }
    return true;
  }

  @Override
  protected Either<Failure, ?> onActivateInternal(
      final ExecutableUserTask element, final BpmnElementContext context) {
    return variableMappingBehavior.applyUserTaskInputMappings(context, element);
  }

  @Override
  protected Either<Failure, ?> onFinalizeActivationInternal(
      final ExecutableUserTask element, final BpmnElementContext context) {
    return userTaskBehavior
        .evaluateUserTaskExpressions(element, context)
        .flatMap(j -> eventSubscriptionBehavior.subscribeToEvents(element, context).map(ok -> j))
        .map(userTaskProperties -> createUserTask(element, context, userTaskProperties))
        .thenDo(
            ok -> stateTransitionBehavior.transitionToActivated(context, element.getEventType()))
        .thenDo(
            result -> {
              if (result.lifecycleState == LifecycleState.CREATED && result.hasAssigneeProp()) {
                assignUserTask(element, context, result.task(), result.getAssigneeProp());
              }
            });
  }

  @Override
  protected Either<Failure, ?> onCompleteInternal(
      final ExecutableUserTask element, final BpmnElementContext context) {
    return variableMappingBehavior
        .applyUserTaskOutputMappings(context, element)
        .thenDo(ok -> eventSubscriptionBehavior.unsubscribeFromEvents(context));
  }

  @Override
  protected Either<Failure, ?> onFinalizeCompletionInternal(
      final ExecutableUserTask element, final BpmnElementContext context) {
    compensationSubscriptionBehaviour.createCompensationSubscription(element, context);
    return stateTransitionBehavior
        .transitionToCompleted(element, context)
        .thenDo(
            completed -> {
              compensationSubscriptionBehaviour.completeCompensationHandler(completed);
              stateTransitionBehavior
                  .executeRuntimeInstructions(element, completed)
                  .ifRight(
                      notInterrupted ->
                          stateTransitionBehavior.takeOutgoingSequenceFlows(element, completed));
            });
  }

  @Override
  protected TransitionOutcome onTerminateInternal(
      final ExecutableUserTask element, final BpmnElementContext context) {

    final var elementInstance = stateBehavior.getElementInstance(context);
    final var taskListeners =
        userTaskBehavior.getTaskListeners(element, elementInstance.getUserTaskKey());

    if (element.hasExecutionListeners() || !taskListeners.isEmpty()) {
      jobBehavior.cancelJob(context);
    }

    eventSubscriptionBehavior.unsubscribeFromEvents(context);
    incidentBehavior.resolveIncidents(context);
    final Optional<UserTaskRecord> cancelingUserTask =
        userTaskBehavior.userTaskCanceling(elementInstance);
    if (cancelingUserTask.isPresent()) {
      final var firstCancelingListener =
          userTaskBehavior
              .getTaskListeners(
                  element, elementInstance.getUserTaskKey(), ZeebeTaskListenerEventType.canceling)
              .stream()
              .findFirst();
      if (firstCancelingListener.isPresent()) {
        jobBehavior.createNewTaskListenerJob(
            context,
            cancelingUserTask.get(),
            element,
            firstCancelingListener.get(),
            Collections.emptyList());
        return TransitionOutcome.AWAIT;
      } else {
        userTaskBehavior.userTaskCanceled(cancelingUserTask.get());
        return TransitionOutcome.CONTINUE;
      }
    } else {
      return TransitionOutcome.CONTINUE;
    }
  }

  @Override
  public void onFinalizeTerminationInternal(
      final ExecutableUserTask element, final BpmnElementContext context) {

    stateTransitionBehavior.executeRuntimeInstructions(element, context);

    final var flowScopeInstance = stateBehavior.getFlowScopeInstance(context);
    eventSubscriptionBehavior
        .findEventTrigger(context)
        .filter(eventTrigger -> flowScopeInstance.isActive())
        .filter(eventTrigger -> !flowScopeInstance.isInterrupted())
        .ifPresentOrElse(
            eventTrigger -> {
              final var terminated =
                  stateTransitionBehavior.transitionToTerminated(context, element.getEventType());
              eventSubscriptionBehavior.activateTriggeredEvent(
                  context.getElementInstanceKey(),
                  terminated.getFlowScopeKey(),
                  eventTrigger,
                  terminated);
            },
            () -> {
              final var terminated =
                  stateTransitionBehavior.transitionToTerminated(context, element.getEventType());
              stateTransitionBehavior.onElementTerminated(element, terminated);
            });
  }

  private UserTaskCreationResult createUserTask(
      final ExecutableUserTask element,
      final BpmnElementContext context,
      final UserTaskProperties userTaskProperties) {
    final var userTaskRecord =
        userTaskBehavior.createNewUserTask(context, element, userTaskProperties);

    final LifecycleState lifecycleState;
    final var firstCreatingListener =
        userTaskBehavior
            .getTaskListeners(
                element, userTaskRecord.getUserTaskKey(), ZeebeTaskListenerEventType.creating)
            .stream()
            .findFirst();
    if (firstCreatingListener.isPresent()) {
      jobBehavior.createNewTaskListenerJob(
          context, userTaskRecord, element, firstCreatingListener.get(), Collections.emptyList());
      lifecycleState = LifecycleState.CREATING;
    } else {
      userTaskRecord.unsetAssignee();
      userTaskBehavior.userTaskCreated(userTaskRecord);
      lifecycleState = LifecycleState.CREATED;
    }

    return new UserTaskCreationResult(userTaskProperties, userTaskRecord, lifecycleState);
  }

  private void assignUserTask(
      final ExecutableUserTask element,
      final BpmnElementContext context,
      final UserTaskRecord userTaskRecord,
      final String assignee) {
    userTaskBehavior.userTaskAssigning(userTaskRecord, assignee);
    userTaskBehavior
        .getTaskListeners(
            element, userTaskRecord.getUserTaskKey(), ZeebeTaskListenerEventType.assigning)
        .stream()
        .findFirst()
        .ifPresentOrElse(
            listener ->
                jobBehavior.createNewTaskListenerJob(
                    context,
                    userTaskRecord,
                    element,
                    listener,
                    userTaskRecord.getChangedAttributes()),
            () -> userTaskBehavior.userTaskAssigned(userTaskRecord, assignee));
  }

  private record UserTaskCreationResult(
      UserTaskProperties props, UserTaskRecord task, LifecycleState lifecycleState) {

    public String getAssigneeProp() {
      return props.getAssignee();
    }

    public boolean hasAssigneeProp() {
      return StringUtils.isNotEmpty(getAssigneeProp());
    }
  }
}
