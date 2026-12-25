/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.message;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.camunda.zeebe.engine.metrics.MessageCorrelationMetrics;
import io.camunda.zeebe.engine.processing.common.EventHandle;
import io.camunda.zeebe.engine.processing.message.MessageCorrelateBehavior.MessageData;
import io.camunda.zeebe.engine.processing.message.command.SubscriptionCommandSender;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartEventSubscriptionRecord;
import java.util.ArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class MessageCorrelateBehaviorTest {

  private static final String TENANT_A = "tenant-a";
  private static final String TENANT_B = "tenant-b";
  private static final String PROCESS_ID = "process";
  private static final String MESSAGE_NAME = "message";
  private static final String CORRELATION_KEY = "key";

  private final EventHandle eventHandle = mock(EventHandle.class);
  private MutableProcessingState processingState;
  private MessageCorrelateBehavior behavior;

  @BeforeEach
  void setUp() {
    behavior =
        new MessageCorrelateBehavior(
            processingState.getMessageStartEventSubscriptionState(),
            processingState.getMessageState(),
            eventHandle,
            mock(StateWriter.class),
            processingState.getMessageSubscriptionState(),
            mock(SubscriptionCommandSender.class),
            processingState.getElementInstanceState(),
            processingState.getBannedInstanceState(),
            false,
            mock(RoutingInfo.class),
            1,
            mock(MessageCorrelationMetrics.class));
  }

  @Test
  void shouldNotCorrelateIfTenantHoldsLock() {
    // given
    subscribe(TENANT_A, 1L);
    lock(TENANT_A);
    final var subscriptions = new Subscriptions();
    final var blockedProcessIds = new ArrayList<String>();

    // when
    behavior.correlateToMessageStartEvents(message(TENANT_A), subscriptions, blockedProcessIds);

    // then
    assertThat(blockedProcessIds).containsExactly(PROCESS_ID);
    assertThat(subscriptions.isEmpty()).isTrue();
    verifyNoInteractions(eventHandle);
  }

  @Test
  void shouldNotCollectSubscriptionIfTenantHoldsLock() {
    // given
    subscribe(TENANT_A, 1L);
    lock(TENANT_A);
    final var subscriptions = new Subscriptions();

    // when
    behavior.collectMessageStartEventSubscriptions(message(TENANT_A), subscriptions);

    // then
    assertThat(subscriptions.isEmpty()).isTrue();
  }

  @Test
  void shouldCollectSubscriptionIfOnlyOtherTenantHoldsLock() {
    // given
    subscribe(TENANT_B, 2L);
    lock(TENANT_A);
    final var subscriptions = new Subscriptions();

    // when
    behavior.collectMessageStartEventSubscriptions(message(TENANT_B), subscriptions);

    // then
    assertThat(subscriptions.contains(wrapString(PROCESS_ID))).isTrue();
  }

  private void lock(final String tenantId) {
    processingState
        .getMessageState()
        .lockCorrelationKey(tenantId, wrapString(PROCESS_ID), wrapString(CORRELATION_KEY), 1L);
  }

  private void subscribe(final String tenantId, final long processDefinitionKey) {
    processingState
        .getMessageStartEventSubscriptionState()
        .put(
            processDefinitionKey,
            new MessageStartEventSubscriptionRecord()
                .setTenantId(tenantId)
                .setBpmnProcessId(wrapString(PROCESS_ID))
                .setMessageName(wrapString(MESSAGE_NAME))
                .setStartEventId(wrapString("start"))
                .setProcessDefinitionKey(processDefinitionKey));
  }

  private static MessageData message(final String tenantId) {
    return new MessageData(
        1L,
        wrapString(MESSAGE_NAME),
        wrapString(CORRELATION_KEY),
        wrapString(""),
        tenantId,
        wrapString(""),
        1L,
        1L);
  }
}
