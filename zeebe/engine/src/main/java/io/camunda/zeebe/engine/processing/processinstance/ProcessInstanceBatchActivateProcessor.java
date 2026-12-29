/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processinstance;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContextImpl;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.MultiInstanceInputCollectionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.multiinstance.MultiInstanceChildActivator;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.streamprocessor.SuspensionAware;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ElementInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;

@ExcludeAuthorizationCheck
public final class ProcessInstanceBatchActivateProcessor
    implements TypedRecordProcessor<ProcessInstanceBatchRecord>,
        SuspensionAware<ProcessInstanceBatchRecord> {

  public static final String PARENT_NOT_FOUND_ERROR_MESSAGE =
      "Expected to activate child for batch element instance, but no parent element instance found for key '%s'. The parent was likely terminated before processing this batch activation.";
  private static final String COMPLETION_CONDITION_FULFILLED_ERROR_MESSAGE =
      "Expected to activate a multi-instance child, but the completion condition of its body '%d' was already fulfilled.";
  private final StateWriter stateWriter;
  private final ElementInstanceState elementInstanceState;
  private final ProcessState processState;
  private final TypedRejectionWriter rejectionWriter;
  private final MultiInstanceInputCollectionBehavior inputCollectionBehavior;
  private final MultiInstanceChildActivator childActivator;

  public ProcessInstanceBatchActivateProcessor(
      final Writers writers,
      final ElementInstanceState elementInstanceState,
      final ProcessState processState,
      final BpmnBehaviors bpmnBehaviors) {
    stateWriter = writers.state();
    this.elementInstanceState = elementInstanceState;
    this.processState = processState;
    rejectionWriter = writers.rejection();
    inputCollectionBehavior = bpmnBehaviors.inputCollectionBehavior();
    childActivator = bpmnBehaviors.multiInstanceChildActivator();
  }

  @Override
  public void processRecord(final TypedRecord<ProcessInstanceBatchRecord> record) {
    final var recordValue = record.getValue();

    final long bodyKey = recordValue.getBatchElementInstanceKey();
    final var body = elementInstanceState.getInstance(bodyKey);
    if (body == null) {
      rejectionWriter.appendRejection(
          record, RejectionType.INVALID_STATE, PARENT_NOT_FOUND_ERROR_MESSAGE.formatted(bodyKey));
      return;
    }
    if (body.isCompletionConditionFulfilled()) {
      rejectionWriter.appendRejection(
          record,
          RejectionType.INVALID_STATE,
          COMPLETION_CONDITION_FULFILLED_ERROR_MESSAGE.formatted(bodyKey));
      return;
    }
    if (body.getBlockedChildren() > 0) {
      rejectionWriter.appendRejection(
          record,
          RejectionType.INVALID_STATE,
          "Expected to activate a multi-instance child, but body '%d' has a child with an unresolved execution limit incident."
              .formatted(bodyKey));
      return;
    }

    final var bodyValue = body.getValue();
    final var element =
        processState.getFlowElement(
            bodyValue.getProcessDefinitionKey(),
            bodyValue.getTenantId(),
            bodyValue.getElementIdBuffer(),
            ExecutableMultiInstanceBody.class);
    int inputSize = body.getMultiInstanceInputSize();
    if (inputSize < 0) {
      // ponytail: read the full collection per step for bodies evaluated before the size was
      // stored.
      final var context = new BpmnElementContextImpl();
      context.init(bodyKey, bodyValue, ProcessInstanceIntent.ELEMENT_ACTIVATED);
      final var collection = inputCollectionBehavior.getInputCollection(element, context);
      if (collection.isLeft()) {
        rejectionWriter.appendRejection(
            record, RejectionType.INVALID_STATE, collection.getLeft().getMessage());
        return;
      }
      inputSize = collection.get().size();
    }
    if (childActivator.completeIfReady(body, inputSize)
        || !childActivator.activateNext(body, element, inputSize)) {
      stateWriter.appendFollowUpEvent(
          record.getKey(), ProcessInstanceBatchIntent.ACTIVATED, recordValue);
    }
  }

  @Override
  public SuspensionAction onSuspended(final TypedRecord<ProcessInstanceBatchRecord> record) {
    return SuspensionAction.BUFFER;
  }

  @Override
  public SuspensionAction onResuming(final TypedRecord<ProcessInstanceBatchRecord> record) {
    return SuspensionAction.PROCESS;
  }
}
