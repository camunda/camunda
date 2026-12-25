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
import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.CREATED;
import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.MIGRATED;
import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.RESOLVED;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.executionlimit.ActivationCount;
import io.camunda.zeebe.engine.state.executionlimit.ExecutionCounterKind;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
class ExecutionLimitIncidentAppliersTest {

  private MutableProcessingState state;
  private EventAppliers appliers;

  @BeforeEach
  void registerAppliers() {
    appliers = new EventAppliers();
    appliers.registerEventAppliers(state);
  }

  @Test
  void shouldTrackOpenIncidentsSeparatelyForTheBodyAndItsChildren() {
    // given
    final var bodyIncident = newIncident(2, BpmnElementType.MULTI_INSTANCE_BODY);
    final var childIncident = newIncident(3, BpmnElementType.SERVICE_TASK);
    final var anotherChildIncident = newIncident(4, BpmnElementType.SERVICE_TASK);
    state.getExecutionCounterState().increment(1, MULTI_INSTANCE_BODY, wrapString("task"));
    state.getExecutionCounterState().increment(1, ELEMENT, wrapString("task"));
    state.getExecutionCounterState().increment(1, ELEMENT, wrapString("task"));

    // when
    apply(5, CREATED, bodyIncident);
    apply(6, CREATED, childIncident);
    apply(7, CREATED, anotherChildIncident);
    apply(6, RESOLVED, childIncident);

    // then
    assertThat(count(MULTI_INSTANCE_BODY, "task")).isEqualTo(new ActivationCount(1, 1, 1));
    assertThat(count(ELEMENT, "task")).isEqualTo(new ActivationCount(2, 2, 1));

    apply(7, RESOLVED, anotherChildIncident);
    apply(5, RESOLVED, bodyIncident);
    assertThat(count(MULTI_INSTANCE_BODY, "task")).isEqualTo(new ActivationCount(1, 1, 0));
    assertThat(count(ELEMENT, "task")).isEqualTo(new ActivationCount(2, 2, 0));
  }

  @Test
  void shouldUnblockOnlyTheBodyOfTheResolvedChild() {
    // given
    newIncident(2, BpmnElementType.MULTI_INSTANCE_BODY);
    newIncident(3, BpmnElementType.MULTI_INSTANCE_BODY);
    final var firstChild = newIncident(4, BpmnElementType.SERVICE_TASK, 2);
    final var secondChild = newIncident(5, BpmnElementType.SERVICE_TASK, 3);
    state.getExecutionCounterState().increment(1, ELEMENT, wrapString("task"));
    state.getExecutionCounterState().increment(1, ELEMENT, wrapString("task"));

    // when
    apply(6, CREATED, firstChild);
    apply(7, CREATED, secondChild);
    apply(6, RESOLVED, firstChild);

    // then
    final var elements = state.getElementInstanceState();
    assertThat(elements.getInstance(2).getBlockedChildren()).isZero();
    assertThat(elements.getInstance(3).getBlockedChildren()).isOne();
    assertThat(count(ELEMENT, "task").unresolved()).isOne();
  }

  @Test
  void shouldMoveOnlyTheOpenMarkWhenTheElementIdChanges() {
    // given
    final var incident = newIncident(2, BpmnElementType.SERVICE_TASK);
    state.getExecutionCounterState().increment(1, ELEMENT, wrapString("task"));
    apply(3, CREATED, incident);

    // when
    final var migrated =
        state
            .getIncidentState()
            .getIncidentRecord(3)
            .setElementId(wrapString("new-id"))
            .setProcessDefinitionKey(10);
    apply(3, MIGRATED, migrated);

    // then
    assertThat(count(ELEMENT, "task")).isEqualTo(new ActivationCount(1, 1, 0));
    assertThat(count(ELEMENT, "new-id")).isEqualTo(new ActivationCount(0, 0, 1));
    assertThat(state.getIncidentState().getIncidentRecord(3).getProcessDefinitionKey())
        .isEqualTo(10);
    apply(3, RESOLVED, migrated);
    assertThat(count(ELEMENT, "new-id")).isEqualTo(ActivationCount.EMPTY);
  }

  @Test
  void shouldNotUseNonExecutionLimitIncidentsAsBreachMarkers() {
    // given
    final var incident =
        newIncident(2, BpmnElementType.SERVICE_TASK).setErrorType(ErrorType.IO_MAPPING_ERROR);
    state.getExecutionCounterState().increment(1, ELEMENT, wrapString("task"));

    // when
    apply(3, CREATED, incident);

    // then
    assertThat(count(ELEMENT, "task")).isEqualTo(new ActivationCount(1, 0, 0));
  }

  private IncidentRecord newIncident(final long elementKey, final BpmnElementType elementType) {
    return newIncident(elementKey, elementType, -1);
  }

  private IncidentRecord newIncident(
      final long elementKey, final BpmnElementType elementType, final long flowScopeKey) {
    state
        .getElementInstanceState()
        .newInstance(
            elementKey,
            new ProcessInstanceRecord()
                .setProcessInstanceKey(1)
                .setFlowScopeKey(flowScopeKey)
                .setBpmnElementType(elementType)
                .setElementId("task"),
            ProcessInstanceIntent.ELEMENT_ACTIVATING);
    return new IncidentRecord()
        .setProcessInstanceKey(1)
        .setElementInstanceKey(elementKey)
        .setElementId(wrapString("task"))
        .setErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED);
  }

  private void apply(final long key, final IncidentIntent intent, final IncidentRecord incident) {
    appliers.applyState(key, intent, incident, appliers.getLatestVersion(intent));
  }

  private ActivationCount count(final ExecutionCounterKind kind, final String elementId) {
    return state.getExecutionCounterState().get(1, kind, wrapString(elementId));
  }
}
