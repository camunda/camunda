/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;

public final class MultiInstanceChildActivator {
  private final Writers writers;
  private final KeyGenerator keyGenerator;

  public MultiInstanceChildActivator(final Writers writers, final KeyGenerator keyGenerator) {
    this.writers = writers;
    this.keyGenerator = keyGenerator;
  }

  public void start(
      final ElementInstance body, final ExecutableMultiInstanceBody element, final int inputSize) {
    if (inputSize == 0 || element.getActivationWindow() == 1) {
      advanceAfterChild(body, element, inputSize);
    } else {
      appendBatchCommand(batchRecord(body, inputSize));
    }
  }

  public void advanceAfterChild(
      final ElementInstance body, final ExecutableMultiInstanceBody element, final int inputSize) {
    if (!completeIfReady(body, inputSize) && element.getActivationWindow() == 1) {
      activateNext(body, element, inputSize);
    }
  }

  public boolean completeIfReady(final ElementInstance body, final int inputSize) {
    if (!MultiInstanceActivationStep.canComplete(body, inputSize)) {
      return false;
    }
    writers
        .command()
        .appendFollowUpCommand(
            body.getKey(), ProcessInstanceIntent.COMPLETE_ELEMENT, body.getValue());
    return true;
  }

  public void resume(final ElementInstance body) {
    if (!MultiInstanceActivationStep.canContinueActivating(body)) {
      return;
    }
    final int size = body.getMultiInstanceInputSize();
    final int remaining = MultiInstanceActivationStep.remaining(body, size);
    if (size < 0 || remaining > 0 || MultiInstanceActivationStep.canComplete(body, size)) {
      appendBatchCommand(batchRecord(body, Math.max(0, remaining)));
    }
  }

  public boolean activateNext(
      final ElementInstance body, final ExecutableMultiInstanceBody element, final int inputSize) {
    final int window = element.getActivationWindow();
    if (!MultiInstanceActivationStep.canActivate(body, inputSize, window)) {
      return false;
    }

    final int remaining = MultiInstanceActivationStep.remaining(body, inputSize);
    final var batch = batchRecord(body, remaining);
    final var childElement = element.getInnerActivity();
    final var child = new ProcessInstanceRecord();
    child.wrap(body.getValue());
    child
        .setFlowScopeKey(body.getKey())
        .setElementId(childElement.getId())
        .setBpmnElementType(childElement.getElementType())
        .setBpmnEventType(childElement.getEventType());

    final long childKey = keyGenerator.nextKey();
    writers
        .state()
        .appendFollowUpEvent(childKey, ProcessInstanceBatchIntent.CHILD_ACTIVATION_RESERVED, batch);
    writers
        .command()
        .appendFollowUpCommand(childKey, ProcessInstanceIntent.ACTIVATE_ELEMENT, child);

    if (window > 1 && remaining > 1) {
      appendBatchCommand(batch.setIndex(remaining - 1));
      return true;
    }
    return false;
  }

  private void appendBatchCommand(final ProcessInstanceBatchRecord batch) {
    writers
        .command()
        .appendFollowUpCommand(keyGenerator.nextKey(), ProcessInstanceBatchIntent.ACTIVATE, batch);
  }

  private static ProcessInstanceBatchRecord batchRecord(
      final ElementInstance body, final int remaining) {
    return new ProcessInstanceBatchRecord()
        .setBatchElementInstanceKey(body.getKey())
        .setProcessInstanceKey(body.getValue().getProcessInstanceKey())
        .setProcessDefinitionKey(body.getValue().getProcessDefinitionKey())
        .setStorageOrdinal(body.getValue().getStorageOrdinal())
        .setIndex(remaining);
  }
}
