/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableActivity;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableExclusiveGateway;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableSequenceFlow;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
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
  }

  private BpmnLoopDetectionBehavior behavior(
      final int max, final Map<BpmnElementType, Integer> byType, final int cooldown) {
    return new BpmnLoopDetectionBehavior(
        elementInstanceState, incidentState, max, byType, cooldown);
  }

  private void unresolvedLoopIncident(final String elementId) {
    when(incidentState.hasUnresolvedLoopDetectionIncident(PROCESS_INSTANCE_KEY, elementId))
        .thenReturn(true);
  }

  private void activationCount(final long count) {
    when(elementInstanceState.getElementActivationCounter(PROCESS_INSTANCE_KEY, ELEMENT_ID))
        .thenReturn(count);
  }

  private void lastBreach(final long count) {
    when(elementInstanceState.getLastElementActivationBreach(PROCESS_INSTANCE_KEY, ELEMENT_ID))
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
    // given: the limit is enabled after this element has already run many times
    final var behavior = behavior(3, Map.of(), 100);

    // when / then: the first breach is immediate; later checks use the recorded breach
    assertThat(regularRaisesAt(behavior, 51)).isTrue();
    lastBreach(51);
    assertThat(regularRaisesAt(behavior, 52)).isFalse();
    assertThat(regularRaisesAt(behavior, 150)).isFalse();
    assertThat(regularRaisesAt(behavior, 151)).isTrue();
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
  void shouldRaiseOnTheActivityWhenItsRoutingGatewayBreachesOneActivationEarlier() {
    // given
    final var activity = new ExecutableActivity("mi-task");
    activity.setElementType(BpmnElementType.SERVICE_TASK);
    final var gateway = exclusiveGatewayRoutingTo(activity);
    final var gatewayContext = gatewayAtFirstBreach(gateway);
    final var behavior = behavior(3, Map.of(), 3);
    activationCount(3);

    // when
    final var defer =
        behavior.isSelectedActivityDueToBreach(gatewayContext, gateway.getOutgoing().getFirst());

    // then
    assertThat(defer).isTrue();
    assertThat(regularRaisesAt(behavior, 4)).isTrue();
  }

  @Test
  void shouldStillEnforceGatewayOnlyLoopsAndExplicitLimits() {
    // given
    final var activity = new ExecutableActivity("mi-task");
    activity.setElementType(BpmnElementType.SERVICE_TASK);
    final var gateway = exclusiveGatewayRoutingTo(activity);
    final var gatewayContext = gatewayAtFirstBreach(gateway);
    final var gatewayOnly = exclusiveGatewayRoutingTo(new ExecutableExclusiveGateway("other-xor"));
    activationCount(3);

    // when / then
    assertThat(
            behavior(3, Map.of(), 3)
                .isSelectedActivityDueToBreach(
                    gatewayAtFirstBreach(gatewayOnly), gatewayOnly.getOutgoing().getFirst()))
        .isFalse();
    assertThat(
            behavior(3, Map.of(BpmnElementType.EXCLUSIVE_GATEWAY, 3), 3)
                .canDeferExclusiveGatewayBreach(gateway))
        .isFalse();
    assertThat(
            behavior(3, Map.of(BpmnElementType.SERVICE_TASK, 0), 3)
                .isSelectedActivityDueToBreach(gatewayContext, gateway.getOutgoing().getFirst()))
        .isFalse();
  }

  private BpmnElementContext gatewayAtFirstBreach(final ExecutableExclusiveGateway gateway) {
    final var context = mock(BpmnElementContext.class);
    when(context.getProcessInstanceKey()).thenReturn(PROCESS_INSTANCE_KEY);
    when(context.getBpmnElementType()).thenReturn(BpmnElementType.EXCLUSIVE_GATEWAY);
    when(context.getElementId()).thenReturn(gateway.getId());
    when(elementInstanceState.getElementActivationCounter(PROCESS_INSTANCE_KEY, gateway.getId()))
        .thenReturn(4L);
    return context;
  }

  private static ExecutableExclusiveGateway exclusiveGatewayRoutingTo(
      final ExecutableFlowNode target) {
    final var gateway = new ExecutableExclusiveGateway("xor");
    final var flow = new ExecutableSequenceFlow("route-to-activity");
    flow.setTarget(target);
    gateway.addOutgoing(flow);
    return gateway;
  }

  @Test
  void shouldNotGrantCooldownWhileEarlierBreachIsUnresolved() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    lastBreach(4);
    unresolvedLoopIncident("mi-task");

    // when / then
    assertThat(regularRaisesAt(behavior, 5)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isTrue();
  }

  @Test
  void shouldGrantCooldownOnceEarlierBreachIsResolved() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    lastBreach(4);
    unresolvedLoopIncident("mi-task");

    // when
    when(incidentState.hasUnresolvedLoopDetectionIncident(PROCESS_INSTANCE_KEY, "mi-task"))
        .thenReturn(false);

    // then
    assertThat(regularRaisesAt(behavior, 5)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isFalse();
  }

  @Test
  void shouldGrantCooldownWhileOnlyOtherElementsHaveUnresolvedIncidents() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    lastBreach(4);
    unresolvedLoopIncident("other-task");

    // when / then
    assertThat(regularRaisesAt(behavior, 5)).isFalse();
  }

  @Test
  void shouldNotCheckUnresolvedBreachesWithinThreshold() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    unresolvedLoopIncident("mi-task");

    // when / then
    assertThat(regularRaisesAt(behavior, 3)).isFalse();
  }

  @Test
  void shouldRaiseOnTheFirstEligibleEmptyBodyAfterNonEmptyBreaches() {
    // given
    final var behavior = behavior(3, Map.of(), 100);

    // when / then
    assertThat(emptyBodyRaisesAt(behavior, 4, false)).isFalse();
    assertThat(emptyBodyRaisesAt(behavior, 5, true)).isTrue();
  }

  @Test
  void shouldThrottleEmptyBodyFromTheLastIncidentUnlessItIsStillOpen() {
    // given
    final var behavior = behavior(3, Map.of(), 3);
    when(elementInstanceState.getLastEmptyMultiInstanceBodyBreach(PROCESS_INSTANCE_KEY, ELEMENT_ID))
        .thenReturn(5L);
    // when / then
    unresolvedLoopIncident("mi-task");
    assertThat(emptyBodyRaisesAt(behavior, 6, true)).isTrue();
    when(incidentState.hasUnresolvedLoopDetectionIncident(PROCESS_INSTANCE_KEY, "mi-task"))
        .thenReturn(false);
    assertThat(emptyBodyRaisesAt(behavior, 7, true)).isFalse();
    assertThat(emptyBodyRaisesAt(behavior, 8, true)).isTrue();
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

    lastBreach(5);
    assertThat(lastChildRaisedIncidentAt(behavior, 4)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 5)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isFalse();
    assertThat(lastChildRaisedIncidentAt(behavior, 7)).isFalse();
    lastBreach(8);
    assertThat(lastChildRaisedIncidentAt(behavior, 8)).isTrue();
  }

  @Test
  void shouldReportLastChildIncidentFromBodySnapshotNotSharedCounter() {
    // given: other body instances of the same element moved the shared counter past a breach point
    final var behavior = behavior(4, Map.of(), 3);
    activationCount(8);
    lastBreach(5);

    // then: the decision follows the body's own latest child, not the shared counter
    assertThat(lastChildRaisedIncidentAt(behavior, 5)).isTrue();
    assertThat(lastChildRaisedIncidentAt(behavior, 6)).isFalse();
  }

  @Test
  void shouldResolveBatchBoundaryAgainstInnerType() {
    // MULTI_INSTANCE_BODY falls back to the global default (10, enabled); SERVICE_TASK caps at 2
    final var behavior = behavior(10, Map.of(BpmnElementType.SERVICE_TASK, 2), 1);
    lastBreach(3);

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
    lastBreach(5);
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
    lastBreach(3);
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
  void shouldNotRaiseForAnEmptyBodyWithinThreshold() {
    final var behavior = behavior(3, Map.of(), 3);

    assertThat(emptyBodyRaisesAt(behavior, 3, true)).isFalse();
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
