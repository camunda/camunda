/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind.ELEMENT;
import static io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind.MULTI_INSTANCE_BODY;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATING;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.executionlimit.ActivationCount;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.Strings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@ExtendWith(ProcessingStateExtension.class)
class ProcessInstanceExecutionCounterApplierTest {

  private static final String TASK = "task";

  private final String processId = Strings.newRandomValidBpmnId();
  private final EventAppliers appliers = new EventAppliers();
  private MutableProcessingState state;
  private long definitionKey;

  @BeforeEach
  void deployProcess() {
    final var model =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .manualTask(TASK)
            .multiInstance(loop -> loop.zeebeInputCollectionExpression("[1, 2]"))
            .endEvent()
            .done();
    definitionKey = state.getKeyGenerator().nextKey();
    final var record =
        new ProcessRecord()
            .setKey(definitionKey)
            .setDeploymentKey(state.getKeyGenerator().nextKey())
            .setBpmnProcessId(wrapString(processId))
            .setVersion(1)
            .setResourceName(wrapString(processId + ".bpmn"))
            .setResource(wrapString(Bpmn.convertToString(model)));
    appliers.registerEventAppliers(state);
    appliers.applyState(
        definitionKey,
        ProcessIntent.CREATED,
        record,
        appliers.getLatestVersion(ProcessIntent.CREATED));
  }

  @Test
  void shouldCountBodyAndChildSeparatelyWithoutChangingHistoricalActivations() {
    // given
    final var keyGenerator = state.getKeyGenerator();
    final long instance = keyGenerator.nextKey();
    final long bodyKey = keyGenerator.nextKey();
    final long oldChildKey = keyGenerator.nextKey();
    final long childKey = keyGenerator.nextKey();
    final var body =
        element(instance, BpmnElementType.MULTI_INSTANCE_BODY, TASK).setFlowScopeKey(instance);
    final var child = element(instance, BpmnElementType.MANUAL_TASK, TASK).setFlowScopeKey(bodyKey);

    // when
    apply(instance, ELEMENT_ACTIVATING, element(instance, BpmnElementType.PROCESS, processId));
    apply(bodyKey, ELEMENT_ACTIVATING, body);
    appliers.applyState(oldChildKey, ELEMENT_ACTIVATING, child, 3);
    apply(childKey, ELEMENT_ACTIVATING, child);

    // then
    final var counters = state.getExecutionCounterState();
    assertThat(counters.get(instance, ELEMENT, wrapString(TASK)).count()).isEqualTo(1);
    assertThat(counters.get(instance, MULTI_INSTANCE_BODY, wrapString(TASK)).count()).isEqualTo(1);
    assertThat(counters.get(instance, ELEMENT, wrapString(processId)))
        .isEqualTo(ActivationCount.EMPTY);
    assertThat(state.getElementInstanceState().getInstance(childKey).getState())
        .isEqualTo(ELEMENT_ACTIVATING);
  }

  @ParameterizedTest
  @EnumSource(
      value = ProcessInstanceIntent.class,
      names = {"ELEMENT_COMPLETED", "ELEMENT_TERMINATED"})
  void shouldKeepCountersWhenReplayingVersionThree(final ProcessInstanceIntent terminalIntent) {
    // given
    final long instance = state.getKeyGenerator().nextKey();
    final var counters = state.getExecutionCounterState();
    counters.increment(instance, ELEMENT, wrapString(TASK));

    // when
    appliers.applyState(
        instance, terminalIntent, element(instance, BpmnElementType.PROCESS, processId), 3);

    // then
    assertThat(counters.get(instance, ELEMENT, wrapString(TASK)).count()).isEqualTo(1);
  }

  @ParameterizedTest
  @EnumSource(
      value = ProcessInstanceIntent.class,
      names = {"ELEMENT_COMPLETED", "ELEMENT_TERMINATED"})
  void shouldClearCountersOnlyWhenTheProcessEnds(final ProcessInstanceIntent terminalIntent) {
    // given
    final long instance = state.getKeyGenerator().nextKey();
    final long taskKey = state.getKeyGenerator().nextKey();
    final var counters = state.getExecutionCounterState();
    final var task = element(instance, BpmnElementType.MANUAL_TASK, TASK);
    counters.increment(instance, ELEMENT, task.getElementIdBuffer());

    // when
    apply(taskKey, terminalIntent, task);

    // then
    assertThat(counters.get(instance, ELEMENT, task.getElementIdBuffer()).count()).isEqualTo(1);

    // when
    apply(instance, terminalIntent, element(instance, BpmnElementType.PROCESS, processId));

    // then
    assertThat(counters.get(instance, ELEMENT, task.getElementIdBuffer()))
        .isEqualTo(ActivationCount.EMPTY);
  }

  private ProcessInstanceRecord element(
      final long instance, final BpmnElementType type, final String elementId) {
    return new ProcessInstanceRecord()
        .setBpmnProcessId(processId)
        .setProcessDefinitionKey(definitionKey)
        .setProcessInstanceKey(instance)
        .setBpmnElementType(type)
        .setElementId(elementId);
  }

  private void apply(
      final long key, final ProcessInstanceIntent intent, final ProcessInstanceRecord record) {
    appliers.applyState(key, intent, record, appliers.getLatestVersion(intent));
  }
}
