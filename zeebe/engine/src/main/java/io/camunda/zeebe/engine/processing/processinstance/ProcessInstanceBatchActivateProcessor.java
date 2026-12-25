/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnLoopDetectionBehavior;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableActivity;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.streamprocessor.SuspensionAware;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;

@ExcludeAuthorizationCheck
public final class ProcessInstanceBatchActivateProcessor
    implements TypedRecordProcessor<ProcessInstanceBatchRecord>,
        SuspensionAware<ProcessInstanceBatchRecord> {

  public static final String PARENT_NOT_FOUND_ERROR_MESSAGE =
      "Expected to activate child for batch element instance, but no parent element instance found for key '%s'. The parent was likely terminated before processing this batch activation.";
  private final StateWriter stateWriter;
  private final TypedCommandWriter commandWriter;
  private final KeyGenerator keyGenerator;
  private final ElementInstanceState elementInstanceState;
  private final ProcessState processState;
  private final TypedRejectionWriter rejectionWriter;
  private final BpmnLoopDetectionBehavior loopDetectionBehavior;

  public ProcessInstanceBatchActivateProcessor(
      final Writers writers,
      final KeyGenerator keyGenerator,
      final ElementInstanceState elementInstanceState,
      final ProcessState processState,
      final BpmnLoopDetectionBehavior loopDetectionBehavior) {
    commandWriter = writers.command();
    stateWriter = writers.state();
    this.keyGenerator = keyGenerator;
    this.elementInstanceState = elementInstanceState;
    this.processState = processState;
    this.loopDetectionBehavior = loopDetectionBehavior;
    rejectionWriter = writers.rejection();
  }

  @Override
  public void processRecord(final TypedRecord<ProcessInstanceBatchRecord> record) {
    final var recordValue = record.getValue();
    final var remainingChildrenToActivate = recordValue.getIndex();

    final var batchElementInstanceKey = record.getValue().getBatchElementInstanceKey();
    final var parentElementInstance = elementInstanceState.getInstance(batchElementInstanceKey);
    if (parentElementInstance == null) {
      rejectionWriter.appendRejection(
          record,
          RejectionType.INVALID_STATE,
          PARENT_NOT_FOUND_ERROR_MESSAGE.formatted(batchElementInstanceKey));
      return;
    }

    if (parentElementInstance.isTerminating()
        || parentElementInstance.isCompletionConditionFulfilled()) {
      writeNextBatchCommand(0, record);
      return;
    }

    if (remainingChildrenToActivate > 0) {
      final var childElement = getInnerActivity(parentElementInstance);
      if (hasBlockedChildFromPreviousStep(parentElementInstance, childElement)) {
        // End the batch right after the child that raised the loop-detection incident. Beyond the
        // threshold this bounds each batch to elementActivationRetryCooldown children. The event
        // reports the children left unactivated, which suspends the batch in the body's state;
        // MultiInstanceBodyProcessor resumes the batch when the blocked child is retried or
        // removed.
        stateWriter.appendFollowUpEvent(
            record.getKey(),
            ProcessInstanceBatchIntent.ACTIVATED,
            copyWithIndex(recordValue, remainingChildrenToActivate));
        return;
      }
      writeActivateChildCommand(parentElementInstance, childElement, recordValue);
    }

    writeNextBatchCommand(remainingChildrenToActivate - 1, record);
  }

  /**
   * Returns whether the child activated by the previous step of this batch raised a loop-detection
   * incident and is still blocked on it.
   *
   * <p>A batch step writes its child's ACTIVATE_ELEMENT command before the next batch command, so
   * that child is always processed before the next step. Its activation is checked through the
   * body's own snapshot of the shared activation counter, which other body instances of the same
   * element can't change; reading the shared counter instead would mix in their activations.
   *
   * <p>Resuming a batch clears the snapshot from the preceding batch so the first step cannot
   * mistake a retried child for one that raised a new incident.
   */
  private boolean hasBlockedChildFromPreviousStep(
      final ElementInstance parentElementInstance, final ExecutableActivity childElement) {
    return parentElementInstance.getNumberOfActiveElementInstances() > 0
        && loopDetectionBehavior.didLastChildActivationRaiseIncident(
            parentElementInstance, childElement.getElementType());
  }

  private void writeActivateChildCommand(
      final ElementInstance parentElementInstance,
      final ExecutableActivity childElement,
      final ProcessInstanceBatchRecord batchRecord) {
    final var childInstanceRecord = createChildInstanceRecord(parentElementInstance, childElement);
    final var childKey = keyGenerator.nextKey();
    stateWriter.appendFollowUpEvent(
        childKey, ProcessInstanceBatchIntent.CHILD_ACTIVATION_QUEUED, batchRecord);
    commandWriter.appendFollowUpCommand(
        childKey, ProcessInstanceIntent.ACTIVATE_ELEMENT, childInstanceRecord);
  }

  private void writeNextBatchCommand(
      final long remainingChildrenToActivate,
      final TypedRecord<ProcessInstanceBatchRecord> record) {
    final var recordValue = record.getValue();
    // schedule the next batch command or finish the batch
    if (remainingChildrenToActivate > 0) {
      writeFollowupBatchCommand(recordValue, remainingChildrenToActivate);
    } else {
      stateWriter.appendFollowUpEvent(
          record.getKey(), ProcessInstanceBatchIntent.ACTIVATED, copyWithIndex(recordValue, 0));
    }
  }

  private void writeFollowupBatchCommand(
      final ProcessInstanceBatchRecord recordValue, final long remainingChildrenToActivate) {
    commandWriter.appendFollowUpCommand(
        keyGenerator.nextKey(),
        ProcessInstanceBatchIntent.ACTIVATE,
        copyWithIndex(recordValue, remainingChildrenToActivate));
  }

  private static ProcessInstanceBatchRecord copyWithIndex(
      final ProcessInstanceBatchRecord recordValue, final long index) {
    return new ProcessInstanceBatchRecord()
        .setProcessInstanceKey(recordValue.getProcessInstanceKey())
        .setStorageOrdinal(recordValue.getStorageOrdinal())
        .setProcessDefinitionKey(recordValue.getProcessDefinitionKey())
        .setBatchElementInstanceKey(recordValue.getBatchElementInstanceKey())
        .setIndex(index);
  }

  private ProcessInstanceRecord createChildInstanceRecord(
      final ElementInstance parentElementInstance, final ExecutableActivity childElement) {
    final var childInstanceRecord = new ProcessInstanceRecord();
    childInstanceRecord.wrap(parentElementInstance.getValue());
    childInstanceRecord
        .setFlowScopeKey(parentElementInstance.getKey())
        .setElementId(childElement.getId())
        .setBpmnElementType(childElement.getElementType())
        .setBpmnEventType(childElement.getEventType());
    return childInstanceRecord;
  }

  @Override
  public SuspensionAction onSuspended(final TypedRecord<ProcessInstanceBatchRecord> record) {
    return SuspensionAction.BUFFER;
  }

  @Override
  public SuspensionAction onResuming(final TypedRecord<ProcessInstanceBatchRecord> record) {
    return SuspensionAction.PROCESS;
  }

  private ExecutableActivity getInnerActivity(final ElementInstance parentElementInstance) {
    final var processDefinition =
        processState
            .getProcessByKeyAndTenant(
                parentElementInstance.getValue().getProcessDefinitionKey(),
                parentElementInstance.getValue().getTenantId())
            .getProcess();

    final var parentElement =
        processDefinition.getElementById(parentElementInstance.getValue().getElementId());
    return ((ExecutableMultiInstanceBody) parentElement).getInnerActivity();
  }
}
