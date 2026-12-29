/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn;

import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnInclusiveGatewayBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCreationHelper;
import io.camunda.zeebe.engine.state.deployment.DeployedProcess;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Arrays;
import java.util.Optional;

/**
 * Checks the preconditions of a state transition command.
 *
 * <p>A process instance can be have concurrent state transitions if a user command is received
 * (e.g. cancel process instance) or if an internal/external event is triggered (e.g. timer boundary
 * event). In this case, the current process instance processing needs to be interrupted be avoid an
 * inconsistent state.
 */
public final class ProcessInstanceStateTransitionGuard {

  private static final String UNSUPPORTED_INTENT_MESSAGE =
      "Expected the check of the preconditions of a command with intent "
          + "[ACTIVATE_ELEMENT,COMPLETE_ELEMENT,TERMINATE_ELEMENT,"
          + "CONTINUE_TERMINATING_ELEMENT,COMPLETE_EXECUTION_LISTENER] but the intent was '%s'";

  private final BpmnStateBehavior stateBehavior;
  private final BpmnInclusiveGatewayBehavior inclusiveGatewayBehavior;

  public ProcessInstanceStateTransitionGuard(final BpmnStateBehavior stateBehavior) {
    this.stateBehavior = stateBehavior;
    inclusiveGatewayBehavior = new BpmnInclusiveGatewayBehavior(stateBehavior);
  }

  /**
   * Checks if the preconditions of the given command are met.
   *
   * @return {@code true} if the preconditions are met and the transition command is valid.
   */
  public Either<Failure, ?> isValidStateTransition(
      final BpmnElementContext context, final ExecutableFlowElement element) {
    return checkStateTransition(context, element).mapLeft(Failure::new);
  }

  private Either<String, ?> checkStateTransition(
      final BpmnElementContext context, final ExecutableFlowElement element) {

    return switch (context.getIntent()) {
      case ACTIVATE_ELEMENT ->
          canActivateDefinition(context)
              .flatMap(ok -> hasActiveFlowScopeInstance(context))
              .flatMap(this::hasUnfulfilledMultiInstanceBody)
              .flatMap(flowScopeInstance -> hasActiveProcessInstance(context, flowScopeInstance))
              .flatMap(ok -> canActivateParallelGateway(context, element))
              .flatMap(ok -> canActivateInclusiveGateway(context, element));
      case COMPLETE_ELEMENT ->
          // an incident is resolved by writing a COMPLETE command when the element instance is in
          // state COMPLETING
          hasElementInstanceWithState(
                  context,
                  ProcessInstanceIntent.ELEMENT_ACTIVATED,
                  ProcessInstanceIntent.ELEMENT_COMPLETING)
              .flatMap(ok -> hasActiveProcessInstance(context))
              .flatMap(processInstance -> hasActiveFlowScopeInstance(context, processInstance));
      case TERMINATE_ELEMENT ->
          hasElementInstanceWithState(
              context,
              ProcessInstanceIntent.ELEMENT_ACTIVATING,
              ProcessInstanceIntent.ELEMENT_ACTIVATED,
              ProcessInstanceIntent.ELEMENT_COMPLETING,
              ProcessInstanceIntent.ELEMENT_TERMINATING);
      case CONTINUE_TERMINATING_ELEMENT ->
          hasElementInstanceWithState(context, ProcessInstanceIntent.ELEMENT_TERMINATING);
      case COMPLETE_EXECUTION_LISTENER ->
          hasElementInstanceWithState(
              context,
              ProcessInstanceIntent.ELEMENT_ACTIVATING,
              ProcessInstanceIntent.ELEMENT_COMPLETING,
              ProcessInstanceIntent.ELEMENT_TERMINATING);
      default -> Either.left(UNSUPPORTED_INTENT_MESSAGE.formatted(context.getIntent()));
    };
  }

  /**
   * Returns {@code alreadyRead} if it is the instance with the given key, otherwise reads it. The
   * guard writes nothing, so an instance read earlier in the same check is still current.
   *
   * @param alreadyRead an instance read earlier in this check, may be {@code null}
   */
  private ElementInstance readOrReuse(final ElementInstance alreadyRead, final long key) {
    return alreadyRead != null && alreadyRead.getKey() == key
        ? alreadyRead
        : stateBehavior.getElementInstance(key);
  }

  private Either<String, ElementInstance> getFlowScopeInstance(
      final BpmnElementContext context, final ElementInstance alreadyRead) {
    final var flowScopeInstance = readOrReuse(alreadyRead, context.getFlowScopeKey());
    if (flowScopeInstance != null) {
      return Either.right(flowScopeInstance);

    } else {
      return Either.left(
          String.format(
              "Expected flow scope instance with key '%d' to be present in state but not found.",
              context.getFlowScopeKey()));
    }
  }

  private Either<String, ElementInstance> getCallActivityInstance(
      final BpmnElementContext context) {
    final var callActivityInstanceKey = context.getParentElementInstanceKey();
    final var callActivityInstance = stateBehavior.getElementInstance(callActivityInstanceKey);
    if (callActivityInstance != null) {
      return Either.right(callActivityInstance);
    } else {
      return Either.left(
          String.format(
              "Expected call activity instance with key '%d' to be present in state but not found.",
              callActivityInstanceKey));
    }
  }

  private Either<String, ElementInstance> hasElementInstanceInState(
      final ElementInstance elementInstance,
      final ProcessInstanceIntent expectedState,
      final ProcessInstanceIntent... otherExpected) {
    return hasElementInstanceInState(elementInstance.getState(), expectedState, otherExpected)
        .map(state -> elementInstance);
  }

  private Either<String, ProcessInstanceIntent> hasElementInstanceInState(
      final ProcessInstanceIntent currentState,
      final ProcessInstanceIntent expectedState,
      final ProcessInstanceIntent... otherExpected) {
    if (expectedState != currentState && !Arrays.asList(otherExpected).contains(currentState)) {
      return Either.left(
          String.format(
              "Expected element instance to be in state '%s' or one of '%s' but was '%s'.",
              expectedState, Arrays.toString(otherExpected), currentState));
    } else {
      return Either.right(currentState);
    }
  }

  private Either<String, ?> hasElementInstanceWithState(
      final BpmnElementContext context,
      final ProcessInstanceIntent expectedState,
      final ProcessInstanceIntent... otherExpected) {
    final var currentState = stateBehavior.getElementInstanceState(context.getElementInstanceKey());
    if (currentState == null) {
      return Either.left(
          String.format(
              "Expected element instance with key '%d' to be present in state but not found.",
              context.getElementInstanceKey()));
    }
    return hasElementInstanceInState(currentState, expectedState, otherExpected);
  }

  private boolean isElementActivating(final BpmnElementContext context) {
    return stateBehavior.getElementInstanceState(context.getElementInstanceKey())
        == ProcessInstanceIntent.ELEMENT_ACTIVATING;
  }

  private Either<String, ElementInstance> hasFlowScopeInstanceInState(
      final ElementInstance flowScopeInstance, final ProcessInstanceIntent expectedState) {
    final var currentState = flowScopeInstance.getState();
    if (currentState != expectedState) {
      return Either.left(
          String.format(
              "Expected flow scope instance to be in state '%s' but was '%s'.",
              expectedState, currentState));

    } else {
      return Either.right(flowScopeInstance);
    }
  }

  private Either<String, ElementInstance> hasNonInterruptedFlowScope(
      final ElementInstance flowScopeInstance, final BpmnElementContext context) {
    final var interruptingElementId = flowScopeInstance.getInterruptingElementId();
    if (flowScopeInstance.isInterrupted()
        && !interruptingElementId.equals(context.getElementId())) {
      return Either.left(
          String.format(
              "Expected flow scope instance to be not interrupted but was interrupted by an event with id '%s'.",
              BufferUtil.bufferAsString(interruptingElementId)));

    } else {
      return Either.right(flowScopeInstance);
    }
  }

  private Either<String, ElementInstance> hasUnfulfilledMultiInstanceBody(
      final ElementInstance flowScopeInstance) {
    if (flowScopeInstance != null
        && flowScopeInstance.getValue().getBpmnElementType() == BpmnElementType.MULTI_INSTANCE_BODY
        && flowScopeInstance.isCompletionConditionFulfilled()) {
      return Either.left(
          "Expected to activate a multi-instance child, but the completion condition of its body '%d' was already fulfilled."
              .formatted(flowScopeInstance.getKey()));
    }
    return Either.right(flowScopeInstance);
  }

  private Either<String, ElementInstance> hasActiveFlowScopeInstance(
      final BpmnElementContext context) {
    return hasActiveFlowScopeInstance(context, null);
  }

  /**
   * Checks that the flow scope is active and not interrupted. A child process has its call activity
   * as flow scope.
   *
   * @param alreadyRead an instance read earlier in this check, reused if it is the flow scope
   * @return the checked instance, or {@code null} for a root process, which has no flow scope
   */
  private Either<String, ElementInstance> hasActiveFlowScopeInstance(
      final BpmnElementContext context, final ElementInstance alreadyRead) {
    if (context.getBpmnElementType() != BpmnElementType.PROCESS) {
      return getFlowScopeInstance(context, alreadyRead)
          .flatMap(
              flowScopeInstance ->
                  hasFlowScopeInstanceInState(
                      flowScopeInstance, ProcessInstanceIntent.ELEMENT_ACTIVATED))
          .flatMap(flowScopeInstance -> hasNonInterruptedFlowScope(flowScopeInstance, context));

    } else if (context.getParentProcessInstanceKey() > 0) {
      // a child process has a call activity instance (parentElementInstance) as special flow scope
      return getCallActivityInstance(context)
          .flatMap(
              callActivityInstance ->
                  hasElementInstanceInState(
                      callActivityInstance, ProcessInstanceIntent.ELEMENT_ACTIVATED))
          .flatMap(
              callActivityInstance -> hasNonInterruptedFlowScope(callActivityInstance, context));

    } else {
      // a root process has no flow scope instance
      return Either.right(null);
    }
  }

  private Either<String, ElementInstance> hasActiveProcessInstance(
      final BpmnElementContext context) {
    return hasActiveProcessInstance(context, null);
  }

  /**
   * Checks that the process instance is not interrupted by a runtime instruction.
   *
   * @param alreadyRead an instance read earlier in this check, reused if it is the process instance
   * @return the process instance, or {@code null} if it was not looked up or does not exist
   */
  private Either<String, ElementInstance> hasActiveProcessInstance(
      final BpmnElementContext context, final ElementInstance alreadyRead) {
    if (context.getBpmnElementType() == BpmnElementType.PROCESS) {
      return Either.right(null);
    }
    final var processInstance = readOrReuse(alreadyRead, context.getProcessInstanceKey());
    if (processInstance == null) {
      return Either.right(null);
    }
    if (processInstance.isInterruptedByRuntimeInstruction()) {
      return Either.left(
          String.format(
              "Expected process instance to be active but was interrupted by an event with id '%s'.",
              BufferUtil.bufferAsString(processInstance.getInterruptingElementId())));
    } else {
      return Either.right(processInstance);
    }
  }

  /**
   * A delete or suspend can be processed between an accepted creation and the activation of its
   * process. Resolving an incident raised while the process was activating retries the activation
   * of an existing instance, which must still be possible.
   *
   * <p>A draining version is accepted: every creation path rejects new instances of a draining
   * version, so only an instance accepted before the drain started gets here. Its caller already
   * got the instance's key, and the drain ends once the instance ends. See
   * https://github.com/camunda/camunda/issues/70761
   *
   * <p>A suspended version is still rejected. Rejecting the activation sends no response: the
   * caller of a plain creation already got the new instance's key, and the caller of a creation
   * with result waits until its request times out.
   */
  private Either<String, ?> canActivateDefinition(final BpmnElementContext context) {
    if (context.getBpmnElementType() != BpmnElementType.PROCESS || isElementActivating(context)) {
      return Either.right(null);
    }
    final long processDefinitionKey = context.getProcessDefinitionKey();
    if (!stateBehavior.isSuspended(processDefinitionKey)) {
      return Either.right(null);
    }
    return stateBehavior
        .getProcess(processDefinitionKey, context.getTenantId())
        .<Either<String, ?>>map(
            process ->
                Either.left(
                    ProcessInstanceCreationHelper.ERROR_MESSAGE_PROCESS_IS_SUSPENDED.formatted(
                        BufferUtil.bufferAsString(process.getBpmnProcessId()),
                        process.getVersion(),
                        process.getKey())))
        .orElseGet(() -> Either.right(null));
  }

  private Either<String, ?> canActivateParallelGateway(
      final BpmnElementContext context, final ExecutableFlowElement executableFlowElement) {
    if (context.getBpmnElementType() != BpmnElementType.PARALLEL_GATEWAY) {
      return Either.right(null);
    }

    // Accept after incident resolved
    if (isElementActivating(context)) {
      return Either.right(null);
    }

    final var element = (ExecutableFlowNode) executableFlowElement;
    final int numberOfIncomingSequenceFlows = element.getIncoming().size();
    final int numberOfTakenSequenceFlows =
        stateBehavior.getNumberOfTakenSequenceFlows(context.getFlowScopeKey(), element.getId());
    return numberOfTakenSequenceFlows >= numberOfIncomingSequenceFlows
        ? Either.right(null)
        : Either.left(
            String.format(
                "Expected to be able to activate parallel gateway '%s',"
                    + " but not all sequence flows have been taken.",
                BufferUtil.bufferAsString(element.getId())));
  }

  private Either<String, ?> canActivateInclusiveGateway(
      final BpmnElementContext context, final ExecutableFlowElement executableFlowElement) {
    if (context.getBpmnElementType() != BpmnElementType.INCLUSIVE_GATEWAY) {
      return Either.right(null);
    }

    final var element = (ExecutableFlowNode) executableFlowElement;
    final int numberOfIncomingSequenceFlows = element.getIncoming().size();
    final int numberOfTakenSequenceFlows =
        stateBehavior.getNumberOfTakenSequenceFlows(context.getFlowScopeKey(), element.getId());

    // Accept after incident resolved
    if (isElementActivating(context)) {
      return Either.right(null);
    }

    // Accept if all incoming sequence flows were taken at least once
    if (numberOfTakenSequenceFlows >= numberOfIncomingSequenceFlows) {
      return Either.right(null);
    } else if (numberOfTakenSequenceFlows == 0) {
      return Either.left(
          String.format(
              "Expected to be able to activate inclusive gateway '%s',"
                  + " but the inclusive gateway way already activated.",
              BufferUtil.bufferAsString(element.getId())));
    }

    final Optional<DeployedProcess> deployedProcess =
        stateBehavior.getProcess(context.getProcessDefinitionKey(), context.getTenantId());

    if (deployedProcess.isEmpty()) {
      return Either.left(
          String.format(
              "Expected to find a deployed process for process definition key '%d', but none found.",
              context.getProcessDefinitionKey()));
    }

    if (inclusiveGatewayBehavior.hasActivePathToTheGateway(
        context, element, deployedProcess.get().getProcess())) {
      return Either.left(
          String.format(
              "Expected to be able to activate inclusive gateway '%s',"
                  + " but not all satisfied sequence flows have been taken.",
              BufferUtil.bufferAsString(element.getId())));
    }

    return Either.right(null);
  }
}
