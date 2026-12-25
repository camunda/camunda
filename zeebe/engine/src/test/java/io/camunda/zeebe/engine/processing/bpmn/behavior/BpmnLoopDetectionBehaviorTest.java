/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import java.util.function.Function;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the loop-detection threshold and retry-cooldown arithmetic. The engine-level
 * behaviour (raising and resolving the incident) is covered by the {@code
 * LoopDetection*IncidentTest} integration tests; here we verify the pure decision logic in
 * isolation.
 */
final class BpmnLoopDetectionBehaviorTest {

  private static final long PROCESS_INSTANCE_KEY = 42L;
  private static final DirectBuffer ELEMENT_ID = BufferUtil.wrapString("mi-task");

  private final MutableElementInstanceState elementInstanceState =
      mock(MutableElementInstanceState.class);
  private final IncidentState incidentState = mock(IncidentState.class);
  private final BpmnElementContext serviceTaskContext = mock(BpmnElementContext.class);

  @BeforeEach
  void setUp() {
    when(serviceTaskContext.getProcessInstanceKey()).thenReturn(PROCESS_INSTANCE_KEY);
    when(serviceTaskContext.getElementId()).thenReturn(ELEMENT_ID);
    when(serviceTaskContext.getBpmnElementType()).thenReturn(BpmnElementType.SERVICE_TASK);
    when(incidentState.getProcessInstanceIncidentKey(anyLong()))
        .thenReturn((long) IncidentState.MISSING_INCIDENT);
  }

  private BpmnLoopDetectionBehavior behavior(
      final int max, final Map<BpmnElementType, Integer> byType, final int cooldown) {
    return new BpmnLoopDetectionBehavior(
        elementInstanceState, incidentState, max, byType, cooldown);
  }

  private void unresolvedConditionIncident(final long elementInstanceKey, final String elementId) {
    doAnswer(
            invocation -> {
              final Function<Long, Boolean> visitor = invocation.getArgument(1);
              visitor.apply(elementInstanceKey);
              return null;
            })
        .when(elementInstanceState)
        .forEachChildKey(eq(PROCESS_INSTANCE_KEY), any());
    final long incidentKey = elementInstanceKey + 1000;
    when(incidentState.getProcessInstanceIncidentKey(elementInstanceKey)).thenReturn(incidentKey);
    when(incidentState.getIncidentRecord(incidentKey))
        .thenReturn(
            new IncidentRecord()
                .setErrorType(ErrorType.CONDITION_ERROR)
                .setElementId(BufferUtil.wrapString(elementId)));
  }

  private void resolveIncident(final long elementInstanceKey) {
    when(incidentState.getProcessInstanceIncidentKey(elementInstanceKey))
        .thenReturn((long) IncidentState.MISSING_INCIDENT);
  }

  private void activationCount(final long count) {
    when(elementInstanceState.getElementActivationCounter(PROCESS_INSTANCE_KEY, ELEMENT_ID))
        .thenReturn(count);
  }

  private boolean regularRaisesAt(final BpmnLoopDetectionBehavior behavior, final long count) {
    activationCount(count);
    return behavior.checkActivationThreshold(serviceTaskContext).isLeft();
  }

  private boolean lastChildRaisedIncidentAt(
      final BpmnLoopDetectionBehavior behavior, final long childActivationCount) {
    final var body = new ElementInstance();
    body.getValue()
        .setProcessInstanceKey(PROCESS_INSTANCE_KEY)
        .setElementId(BufferUtil.bufferAsString(ELEMENT_ID));
    body.setLastChildActivationCount(childActivationCount);
    return behavior.didLastChildActivationRaiseIncident(body, BpmnElementType.SERVICE_TASK);
  }

  private boolean childRaisesAt(final BpmnLoopDetectionBehavior behavior, final long count) {
    activationCount(count);
    return behavior.checkMultiInstanceChildActivationThreshold(serviceTaskContext).isLeft();
  }

  // ---------------------------------------------------------------------------
  // checkActivationThreshold
  // ---------------------------------------------------------------------------

  @Test
  void shouldNotRaiseWithinThreshold() {
    final var behavior = behavior(3, Map.of(), 1);

    assertThat(regularRaisesAt(behavior, 1)).isFalse();
    assertThat(regularRaisesAt(behavior, 2)).isFalse();
    assertThat(regularRaisesAt(behavior, 3)).isFalse();
  }

  @Test
  void shouldRaiseOnFirstActivationBeyondThreshold() {
    final var behavior = behavior(3, Map.of(), 3);

    assertThat(regularRaisesAt(behavior, 4)).isTrue();
  }

  @Test
  void shouldThrottleRegularReRaisingByCooldown() {
    final var behavior = behavior(3, Map.of(), 3);

    // fires on the first breach (4), then every cooldown (3) activations after that
    assertThat(regularRaisesAt(behavior, 4)).isTrue();
    assertThat(regularRaisesAt(behavior, 5)).isFalse();
    assertThat(regularRaisesAt(behavior, 6)).isFalse();
    assertThat(regularRaisesAt(behavior, 7)).isTrue();
    assertThat(regularRaisesAt(behavior, 8)).isFalse();
    assertThat(regularRaisesAt(behavior, 9)).isFalse();
    assertThat(regularRaisesAt(behavior, 10)).isTrue();
  }

  @Test
  void shouldRaiseOnEveryActivationWhenCooldownIsOne() {
    final var behavior = behavior(3, Map.of(), 1);

    assertThat(regularRaisesAt(behavior, 4)).isTrue();
    assertThat(regularRaisesAt(behavior, 5)).isTrue();
    assertThat(regularRaisesAt(behavior, 6)).isTrue();
  }

  @Test
  void shouldRaiseOnEveryActivationWhenCooldownIsZero() {
    final var behavior = behavior(3, Map.of(), 0);

    assertThat(regularRaisesAt(behavior, 4)).isTrue();
    assertThat(regularRaisesAt(behavior, 5)).isTrue();
    assertThat(regularRaisesAt(behavior, 6)).isTrue();
  }

  @Test
  void shouldNotRaiseWhenElementTypeIsDisabled() {
    final var behavior = behavior(3, Map.of(BpmnElementType.SERVICE_TASK, 0), 1);

    assertThat(regularRaisesAt(behavior, 100)).isFalse();
  }

  @Test
  void shouldUsePerTypeOverrideForRegularCheck() {
    final var behavior = behavior(10, Map.of(BpmnElementType.SERVICE_TASK, 2), 1);

    assertThat(regularRaisesAt(behavior, 2)).isFalse();
    assertThat(regularRaisesAt(behavior, 3)).isTrue();
  }

  @Test
  void shouldNotGrantCooldownWhileEarlierBreachIsUnresolved() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    unresolvedConditionIncident(7L, "mi-task");

    // when / then
    assertThat(regularRaisesAt(behavior, 5)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isTrue();
  }

  @Test
  void shouldGrantCooldownOnceEarlierBreachIsResolved() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    unresolvedConditionIncident(7L, "mi-task");

    // when
    resolveIncident(7L);

    // then
    assertThat(regularRaisesAt(behavior, 5)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isFalse();
  }

  @Test
  void shouldGrantCooldownWhileOnlyOtherElementsHaveUnresolvedIncidents() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    unresolvedConditionIncident(7L, "other-task");

    // when / then
    assertThat(regularRaisesAt(behavior, 5)).isFalse();
  }

  @Test
  void shouldNotCheckUnresolvedBreachesWithinThreshold() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    unresolvedConditionIncident(7L, "mi-task");

    // when / then
    assertThat(regularRaisesAt(behavior, 3)).isFalse();
  }

  // ---------------------------------------------------------------------------
  // didLastChildActivationRaiseIncident (batch boundary)
  // ---------------------------------------------------------------------------

  @Test
  void shouldNotReportIncidentWithinThreshold() {
    final var behavior = behavior(4, Map.of(), 1);

    assertThat(lastChildRaisedIncidentAt(behavior, 0)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 4)).isFalse();
  }

  @Test
  void shouldReportLastChildRaisedIncidentOnCooldownBoundary() {
    final var behavior = behavior(4, Map.of(), 3);

    // the batch ends after the children raising an incident: 5, then every 3rd (8, 11)
    assertThat(lastChildRaisedIncidentAt(behavior, 4)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 5)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 7)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 8)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 11)).isTrue();
  }

  @Test
  void shouldReportLastChildIncidentFromBodySnapshotNotSharedCounter() {
    // given: other body instances of the same element moved the shared counter past a breach point
    final var behavior = behavior(4, Map.of(), 3);
    activationCount(8);

    // then: the decision follows the body's own latest child, not the shared counter
    assertThat(lastChildRaisedIncidentAt(behavior, 5)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isFalse();
  }

  @Test
  void shouldResolveBatchBoundaryAgainstInnerType() {
    // MULTI_INSTANCE_BODY falls back to the global default (10, enabled); SERVICE_TASK caps at 2
    final var behavior = behavior(10, Map.of(BpmnElementType.SERVICE_TASK, 2), 1);

    assertThat(lastChildRaisedIncidentAt(behavior, 2)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 3)).isTrue();
  }

  @Test
  void shouldNotEndBatchWhenBodyTypeDisabled() {
    // disabling MULTI_INSTANCE_BODY turns the batch boundary off, even when the inner type breaches
    final var behavior =
        behavior(
            10,
            Map.of(
                BpmnElementType.MULTI_INSTANCE_BODY, 0,
                BpmnElementType.SERVICE_TASK, 2),
            1);

    assertThat(lastChildRaisedIncidentAt(behavior, 100)).isFalse();
  }

  @Test
  void shouldNotEndBatchWhenInnerTypeDisabled() {
    final var behavior = behavior(10, Map.of(BpmnElementType.SERVICE_TASK, 0), 1);

    assertThat(lastChildRaisedIncidentAt(behavior, 100)).isFalse();
  }

  // ---------------------------------------------------------------------------
  // checkMultiInstanceChildActivationThreshold
  // ---------------------------------------------------------------------------

  @Test
  void shouldNotRaiseChildWithinThreshold() {
    final var behavior = behavior(4, Map.of(), 1);

    assertThat(childRaisesAt(behavior, 4)).isFalse();
  }

  @Test
  void shouldRaiseChildBeyondThreshold() {
    final var behavior = behavior(4, Map.of(), 1);

    assertThat(childRaisesAt(behavior, 5)).isTrue();
  }

  @Test
  void shouldThrottleChildReRaisingByCooldown() {
    final var behavior = behavior(4, Map.of(), 3);

    // fires on the first breach (5), then every cooldown (3) activations after that
    assertThat(childRaisesAt(behavior, 5)).isTrue();
    assertThat(childRaisesAt(behavior, 6)).isFalse();
    assertThat(childRaisesAt(behavior, 7)).isFalse();
    assertThat(childRaisesAt(behavior, 8)).isTrue();
  }

  @Test
  void shouldDisableChildCheckWhenBodyTypeDisabled() {
    // MULTI_INSTANCE_BODY = 0 disables loop detection for MI children, even though SERVICE_TASK
    // caps
    // at 2
    final var behavior =
        behavior(
            10,
            Map.of(
                BpmnElementType.MULTI_INSTANCE_BODY, 0,
                BpmnElementType.SERVICE_TASK, 2),
            1);

    assertThat(childRaisesAt(behavior, 100)).isFalse();
  }

  @Test
  void shouldHonorChildOverrideWhenGlobalLimitIsDisabled() {
    // given
    final var behavior = behavior(0, Map.of(BpmnElementType.SERVICE_TASK, 2), 1);

    // when / then
    assertThat(childRaisesAt(behavior, 2)).isFalse();
    assertThat(childRaisesAt(behavior, 3)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 3)).isTrue();
  }

  @Test
  void shouldResolveChildThresholdAgainstChildType() {
    // MULTI_INSTANCE_BODY enabled via the global default (10); the child is capped by
    // SERVICE_TASK=2
    final var behavior = behavior(10, Map.of(BpmnElementType.SERVICE_TASK, 2), 1);

    assertThat(childRaisesAt(behavior, 2)).isFalse();
    assertThat(childRaisesAt(behavior, 3)).isTrue();
  }

  // ---------------------------------------------------------------------------
  // checkEmptyMultiInstanceBodyActivationThreshold
  // ---------------------------------------------------------------------------

  private boolean emptyBodyRaisesAt(
      final BpmnLoopDetectionBehavior behavior, final long count, final boolean empty) {
    when(elementInstanceState.getMultiInstanceBodyActivationCounter(
            PROCESS_INSTANCE_KEY, ELEMENT_ID))
        .thenReturn(count);
    return behavior
        .checkEmptyMultiInstanceBodyActivationThreshold(
            serviceTaskContext, BpmnElementType.SERVICE_TASK, () -> empty)
        .isLeft();
  }

  @Test
  void shouldRaiseForEmptyBodyBeyondThresholdWithCooldown() {
    final var behavior = behavior(3, Map.of(), 3);

    assertThat(emptyBodyRaisesAt(behavior, 3, true)).isFalse();
    assertThat(emptyBodyRaisesAt(behavior, 4, true)).isTrue();
    assertThat(emptyBodyRaisesAt(behavior, 5, true)).isFalse();
    assertThat(emptyBodyRaisesAt(behavior, 7, true)).isTrue();
  }

  @Test
  void shouldNotRaiseForNonEmptyBodyBeyondThreshold() {
    final var behavior = behavior(3, Map.of(), 1);

    assertThat(emptyBodyRaisesAt(behavior, 4, false)).isFalse();
  }

  @Test
  void shouldNotEvaluateCollectionWithinThreshold() {
    final var behavior = behavior(3, Map.of(), 1);
    when(elementInstanceState.getMultiInstanceBodyActivationCounter(
            PROCESS_INSTANCE_KEY, ELEMENT_ID))
        .thenReturn(3L);

    assertThat(
            behavior
                .checkEmptyMultiInstanceBodyActivationThreshold(
                    serviceTaskContext,
                    BpmnElementType.SERVICE_TASK,
                    () -> {
                      throw new AssertionError("collection must not be evaluated");
                    })
                .isRight())
        .isTrue();
  }

  @Test
  void shouldNotRaiseForEmptyBodyWhenBodyOrInnerTypeDisabled() {
    assertThat(
            emptyBodyRaisesAt(
                behavior(3, Map.of(BpmnElementType.MULTI_INSTANCE_BODY, 0), 1), 100, true))
        .isFalse();
    assertThat(
            emptyBodyRaisesAt(behavior(3, Map.of(BpmnElementType.SERVICE_TASK, 0), 1), 100, true))
        .isFalse();
  }
}
