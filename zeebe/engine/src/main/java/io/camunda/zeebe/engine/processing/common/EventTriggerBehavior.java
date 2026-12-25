/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.common;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContextImpl;
import io.camunda.zeebe.engine.processing.bpmn.ProcessInstanceLifecycle;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnIncidentBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnLoopDetectionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableBusinessRuleTask;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCallActivity;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCatchEvent;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableJobWorkerElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableScriptTask;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableStartEvent;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.processing.variable.VariableBehavior;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.EventScopeInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessEventRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessEventIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public class EventTriggerBehavior {

  private final ProcessInstanceRecord eventRecord = new ProcessInstanceRecord();
  private final ProcessEventRecord processEventRecord = new ProcessEventRecord();
  private final VariableSourceRecord eventPayloadSource = new VariableSourceRecord();

  private final KeyGenerator keyGenerator;
  private final CatchEventBehavior catchEventBehavior;
  private final TypedCommandWriter commandWriter;
  private final StateWriter stateWriter;
  private final ElementInstanceState elementInstanceState;
  private final EventScopeInstanceState eventScopeInstanceState;
  private final BpmnStateBehavior stateBehavior;
  private final BpmnLoopDetectionBehavior loopDetectionBehavior;
  private final BpmnIncidentBehavior incidentBehavior;

  private final VariableBehavior variableBehavior;

  public EventTriggerBehavior(
      final KeyGenerator keyGenerator,
      final CatchEventBehavior catchEventBehavior,
      final Writers writers,
      final ProcessingState processingState,
      final BpmnStateBehavior stateBehavior,
      final VariableBehavior variableBehavior,
      final BpmnLoopDetectionBehavior loopDetectionBehavior,
      final BpmnIncidentBehavior incidentBehavior) {
    this.keyGenerator = keyGenerator;
    this.catchEventBehavior = catchEventBehavior;
    commandWriter = writers.command();
    stateWriter = writers.state();

    elementInstanceState = processingState.getElementInstanceState();
    eventScopeInstanceState = processingState.getEventScopeInstanceState();

    this.variableBehavior = variableBehavior;
    this.stateBehavior = stateBehavior;
    this.loopDetectionBehavior = loopDetectionBehavior;
    this.incidentBehavior = incidentBehavior;
  }

  public void triggerEventSubProcess(
      final ExecutableStartEvent startEvent,
      final long flowScopeElementInstanceKey,
      final ProcessInstanceRecord recordValue,
      final DirectBuffer variables) {

    final var flowScopeElementInstance =
        requireNonNull(elementInstanceState.getInstance(flowScopeElementInstanceKey));

    if (flowScopeElementInstance.isInterrupted()
        && !flowScopeElementInstance
            .getInterruptingElementId()
            .equals(startEvent.getEventSubProcess())) {
      // the flow scope is already interrupted - discard this event
      return;
    }

    final var flowScopeContext =
        new BpmnElementContextImpl()
            .copy(
                flowScopeElementInstanceKey,
                flowScopeElementInstance.getValue(),
                flowScopeElementInstance.getState());

    final var eventTrigger = eventScopeInstanceState.peekEventTrigger(flowScopeElementInstanceKey);
    if (eventTrigger == null) {
      // the activity (i.e. its event scope) is left - discard the event
      return;
    }

    if (startEvent.interrupting()) {
      catchEventBehavior.unsubscribeEventSubprocesses(flowScopeContext);

      final var noActiveChildInstances = terminateChildInstances(flowScopeContext);
      if (!noActiveChildInstances) {
        // activation of event sub process happens in flow scope of last child terminated
        return;
      }
    }

    activateTriggeredEvent(
        eventTrigger.getEventKey(),
        startEvent,
        flowScopeElementInstanceKey,
        flowScopeElementInstanceKey,
        recordValue,
        variables);
  }

  private boolean terminateChildInstances(final BpmnElementContext flowScopeContext) {
    // we need to go to the parent and delete all children to trigger the interrupting event sub
    // process
    elementInstanceState.getChildren(flowScopeContext.getElementInstanceKey()).stream()
        .filter(child -> ProcessInstanceLifecycle.canTerminate(child.getState()))
        .map(
            childInstance ->
                flowScopeContext.copy(
                    childInstance.getKey(), childInstance.getValue(), childInstance.getState()))
        .forEach(
            childInstanceContext ->
                commandWriter.appendFollowUpCommand(
                    childInstanceContext.getElementInstanceKey(),
                    ProcessInstanceIntent.TERMINATE_ELEMENT,
                    childInstanceContext.getRecordValue()));

    final var elementInstance =
        requireNonNull(elementInstanceState.getInstance(flowScopeContext.getElementInstanceKey()));
    final var activeChildInstances = elementInstance.getNumberOfActiveElementInstances();

    return activeChildInstances == 0;
  }

  /**
   * Triggers a process by updating the state with a new {@link ProcessEventIntent#TRIGGERING}
   * event.
   *
   * <p>NOTE: this method assumes that the caller already verified that the target can accept new
   * events!
   *
   * @param processDefinitionKey the event's corresponding process definition key
   * @param processInstanceKey the event's corresponding process instance key
   * @param storageOrdinal the storage ordinal of the event trigger
   * @param tenantId the tenant ID of the event trigger
   * @param eventScopeKey the event's scope key, which used to index the trigger in {@link
   *     io.camunda.zeebe.engine.state.immutable.EventScopeInstanceState}
   * @param catchEventId the ID of the element which should be triggered by the event
   * @param variables the variables/payload of the event (can be empty)
   * @return the key of the process event
   */
  public long triggeringProcessEvent(
      final long processDefinitionKey,
      final long processInstanceKey,
      final int storageOrdinal,
      final String tenantId,
      final long eventScopeKey,
      final DirectBuffer catchEventId,
      final DirectBuffer variables) {
    final var eventKey = keyGenerator.nextKey();
    processEventRecord.reset();
    processEventRecord
        .setScopeKey(eventScopeKey)
        .setTargetElementIdBuffer(catchEventId)
        .setVariablesBuffer(variables)
        .setProcessDefinitionKey(processDefinitionKey)
        .setProcessInstanceKey(processInstanceKey)
        .setStorageOrdinal(storageOrdinal)
        .setTenantId(tenantId);
    stateWriter.appendFollowUpEvent(eventKey, ProcessEventIntent.TRIGGERING, processEventRecord);
    return eventKey;
  }

  /**
   * Marks a process to be triggered by updating the state with a new {@link
   * ProcessEventIntent#TRIGGERED} event.
   *
   * @param processInstanceKey the process instance key of the event trigger
   * @param processDefinitionKey the process instance key of the event trigger
   * @param storageOrdinal the storage ordinal of the event trigger
   * @param tenantId the tenant ID of the event trigger
   * @param eventScopeKey the event's scope key, which is used as identifier for the event trigger
   * @param catchEventId the ID of the element which was triggered by the event
   */
  public void processEventTriggered(
      final long eventTriggerKey,
      final long processDefinitionKey,
      final long processInstanceKey,
      final int storageOrdinal,
      final String tenantId,
      final long eventScopeKey,
      final DirectBuffer catchEventId) {
    processEventRecord.reset();
    processEventRecord
        .setScopeKey(eventScopeKey)
        .setTargetElementIdBuffer(catchEventId)
        .setProcessDefinitionKey(processDefinitionKey)
        .setProcessInstanceKey(processInstanceKey)
        .setStorageOrdinal(storageOrdinal)
        .setTenantId(tenantId);
    stateWriter.appendFollowUpEvent(
        eventTriggerKey, ProcessEventIntent.TRIGGERED, processEventRecord);
  }

  public void activateTriggeredEvent(
      final long processEventKey,
      final ExecutableFlowElement triggeredEvent,
      final long eventScopeKey,
      final long flowScopeKey,
      final ProcessInstanceRecord elementRecord,
      final DirectBuffer variables) {

    eventRecord.reset();
    eventRecord.wrap(elementRecord);
    eventRecord.setFlowScopeKey(flowScopeKey);

    final var flowScope = triggeredEvent.getFlowScope();
    if (flowScope == null) {
      throw new IllegalStateException(
          "Expected to activate triggered event, but flow scope is null");
    }

    // We need to activate the event sub process without writing a Triggered event for the process
    // event. The reason for this is that the event trigger contains variables that are required
    // for applying the variable output mappings of the start event. Writing the triggered event
    // would delete the event trigger, causing us to lose access to these variables.
    if (flowScope.getElementType() == BpmnElementType.EVENT_SUB_PROCESS
        && triggeredEvent.getElementType() == BpmnElementType.START_EVENT) {
      activateEventSubProcess(flowScope);
      return;
    }

    processEventTriggered(
        processEventKey,
        elementRecord.getProcessDefinitionKey(),
        elementRecord.getProcessInstanceKey(),
        elementRecord.getStorageOrdinal(),
        elementRecord.getTenantId(),
        eventScopeKey,
        triggeredEvent.getId());

    eventRecord
        .setBpmnElementType(triggeredEvent.getElementType())
        .setElementId(triggeredEvent.getId())
        .setBpmnEventType(triggeredEvent.getEventType());

    final var eventInstanceKey = keyGenerator.nextKey();

    final var elementTreePath =
        stateBehavior.getElementTreePath(eventInstanceKey, flowScopeKey, elementRecord);
    eventRecord
        .setElementInstancePath(elementTreePath.elementInstancePath())
        .setProcessDefinitionPath(elementTreePath.processDefinitionPath())
        .setCallingElementPath(elementTreePath.callingElementPath());

    // transition to activating and activated directly to pass the variables to this instance
    stateWriter.appendFollowUpEvent(
        eventInstanceKey, ProcessInstanceIntent.ELEMENT_ACTIVATING, eventRecord);
    stateWriter.appendFollowUpEvent(
        eventInstanceKey, ProcessInstanceIntent.ELEMENT_ACTIVATED, eventRecord);

    if (variables.capacity() > 0) {
      try {
        // set as local variables of the element instance to use them for the variable output
        // mapping
        variableBehavior.mergeLocalDocument(
            eventInstanceKey,
            elementRecord.getProcessDefinitionKey(),
            elementRecord.getProcessInstanceKey(),
            elementRecord.getRootProcessInstanceKey(),
            elementRecord.getStorageOrdinal(),
            elementRecord.getBpmnProcessIdBuffer(),
            elementRecord.getTenantId(),
            variables,
            eventPayloadSource(triggeredEvent, eventInstanceKey));
      } catch (final ValidationException e) {
        throw new IllegalArgumentException(
            String.format(
                "Variable validation failed for triggered event '%s' with key '%d': %s",
                triggeredEvent.getId(), eventInstanceKey, e.getMessage()),
            e);
      }
    }

    final var completingContext = new BpmnElementContextImpl();
    completingContext.init(eventInstanceKey, eventRecord, ProcessInstanceIntent.ELEMENT_COMPLETING);
    final var activationCheck = loopDetectionBehavior.checkActivationThreshold(completingContext);
    if (activationCheck.isLeft()) {
      // Completion retry preserves the consumed trigger and the event's local payload.
      stateWriter.appendFollowUpEvent(
          eventInstanceKey, ProcessInstanceIntent.ELEMENT_COMPLETING, eventRecord);
      incidentBehavior.createIncident(activationCheck.getLeft(), completingContext);
    } else {
      commandWriter.appendFollowUpCommand(
          eventInstanceKey, ProcessInstanceIntent.COMPLETE_ELEMENT, eventRecord);
    }
  }

  /**
   * Returns the source of an event payload that the given element caught, with that element as the
   * causing element. An error catch event gives {@code JOB_ERROR}, a message catch element gives
   * {@code MESSAGE_CORRELATION}, a conditional catch event gives {@code CONDITIONAL_EVALUATION}, a
   * FEEL script task gives {@code SCRIPT_RESULT}, a business rule task with a called decision gives
   * {@code DECISION_RESULT}, a call activity gives {@code CALL_ACTIVITY_OUTPUT}, a job worker
   * element with a job type gives {@code JOB_COMPLETION}, any other element gives {@code UNKNOWN}.
   * The returned record is reused by the next call, so write the variables before you derive
   * another source.
   */
  public VariableSourceRecord eventPayloadSource(
      final ExecutableFlowElement catchingElement, final long catchingElementInstanceKey) {
    return eventPayloadSource
        .setType(eventPayloadType(catchingElement))
        .setElementInstanceKey(catchingElementInstanceKey)
        .setElementId(catchingElement.getId());
  }

  private static VariableOperationType eventPayloadType(final ExecutableFlowElement element) {
    // Only a job sends variables with an error. An error end event throws without variables.
    if (element instanceof final ExecutableCatchEvent catchEvent && catchEvent.isError()) {
      return VariableOperationType.JOB_ERROR;
    }
    if (element instanceof final ExecutableCatchEvent catchEvent && catchEvent.isMessage()) {
      return VariableOperationType.MESSAGE_CORRELATION;
    }
    // Only an evaluate conditional request sends variables. A variable change that triggers a
    // conditional catch event sends none.
    if (element instanceof final ExecutableCatchEvent catchEvent && catchEvent.isConditional()) {
      return VariableOperationType.CONDITIONAL_EVALUATION;
    }
    // A script task with an expression stores its result as the payload. A script task with a job
    // type has no expression, so it still gives JOB_COMPLETION below.
    if (element instanceof final ExecutableScriptTask scriptTask
        && scriptTask.getExpression() != null) {
      return VariableOperationType.SCRIPT_RESULT;
    }
    // A business rule task with a called decision stores its result as the payload. One with a job
    // type has no decision id, so it still gives JOB_COMPLETION below.
    if (element instanceof final ExecutableBusinessRuleTask businessRuleTask
        && businessRuleTask.getDecisionId() != null) {
      return VariableOperationType.DECISION_RESULT;
    }
    // A call activity holds the variables of its completed child as its own trigger.
    if (element instanceof ExecutableCallActivity) {
      return VariableOperationType.CALL_ACTIVITY_OUTPUT;
    }
    // Task headers alone create job worker properties. Only a job type tells that a job completed
    // the payload.
    if (element instanceof final ExecutableJobWorkerElement jobWorker
        && jobWorker.getJobWorkerProperties() != null
        && jobWorker.getJobWorkerProperties().getType() != null) {
      return VariableOperationType.JOB_COMPLETION;
    }
    return VariableOperationType.UNKNOWN;
  }

  private void activateEventSubProcess(final ExecutableFlowElement flowScope) {
    eventRecord
        .setBpmnElementType(BpmnElementType.EVENT_SUB_PROCESS)
        .setElementId(flowScope.getId());
    commandWriter.appendNewCommand(ProcessInstanceIntent.ACTIVATE_ELEMENT, eventRecord);
  }
}
