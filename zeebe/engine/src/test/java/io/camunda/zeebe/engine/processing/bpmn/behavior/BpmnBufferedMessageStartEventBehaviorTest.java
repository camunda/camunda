/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.metrics.MessageCorrelationMetrics;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.cases.CaseBehavior;
import io.camunda.zeebe.engine.processing.common.EventTriggerBehavior;
import io.camunda.zeebe.engine.processing.message.command.SubscriptionCommandSender;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalProvider;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.mutable.MutableMessageState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartEventSubscriptionRecord;
import io.camunda.zeebe.protocol.record.intent.MessageStartProcessInstanceRequestIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.time.InstantSource;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The buffered messages here carry a business id of another partition, so picking one up only
 * writes the request event and sends the request.
 */
@ExtendWith(ProcessingStateExtension.class)
final class BpmnBufferedMessageStartEventBehaviorTest {

  private static final String TENANT_A = "tenant-a";
  private static final String TENANT_B = "tenant-b";
  private static final String PROCESS_ID = "process";
  private static final DirectBuffer PROCESS = wrapString(PROCESS_ID);
  private static final String MESSAGE_NAME = "message";
  private static final String BUSINESS_ID = "business-id";
  private static final DirectBuffer KEY = wrapString("key");
  private static final long PROCESS_DEFINITION_KEY = 10L;
  private static final long MESSAGE_KEY = 20L;
  private static final long LATER_MESSAGE_KEY = 21L;
  private static final long HOLDER_KEY = 30L;

  private final StateWriter stateWriter = mock(StateWriter.class);
  private final SubscriptionCommandSender commandSender = mock(SubscriptionCommandSender.class);
  private MutableProcessingState processingState;
  private MutableMessageState messageState;
  private BpmnBufferedMessageStartEventBehavior behavior;

  @BeforeEach
  void setUp() {
    messageState = processingState.getMessageState();
    final var writers = mock(Writers.class);
    when(writers.state()).thenReturn(stateWriter);
    final var routingInfo = mock(RoutingInfo.class);
    when(routingInfo.partitionForCorrelationKey(any()))
        .thenReturn(processingState.getPartitionId() + 1);
    behavior =
        new BpmnBufferedMessageStartEventBehavior(
            processingState,
            mock(KeyGenerator.class),
            mock(EventTriggerBehavior.class),
            mock(BpmnStateBehavior.class),
            mock(StorageOrdinalProvider.class),
            mock(CaseBehavior.class),
            writers,
            commandSender,
            routingInfo,
            InstantSource.system(),
            true,
            mock(MessageCorrelationMetrics.class));
    deployProcessWithSubscription();
  }

  @Test
  void shouldPickUpBufferedMessage() {
    // given
    bufferMessage("key");

    // when
    behavior.correlateNextBufferedMessage(PROCESS, KEY, TENANT_A);

    // then
    verifyPickedUp();
  }

  @Test
  void shouldNotPickUpMessageByCorrelationKeyIfTenantHoldsLock() {
    // given
    bufferMessage("key");
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, 1L);

    // when
    behavior.correlateNextBufferedMessage(PROCESS, KEY, TENANT_A);

    // then
    verifyNoInteractions(stateWriter, commandSender);
  }

  @Test
  void shouldNotPickUpMessageByBusinessIdIfTenantHoldsLock() {
    // given
    bufferMessage("key");
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, 1L);

    // when
    completeHolderOfBusinessId();

    // then
    verifyNoInteractions(stateWriter, commandSender);
  }

  @Test
  void shouldPickUpNextMessageByBusinessIdIfTenantHoldsLockOfFirst() {
    // given - the older message's correlation key is locked, the later one's is free
    bufferMessage(MESSAGE_KEY, "key");
    bufferMessage(LATER_MESSAGE_KEY, "other-key");
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, 1L);

    // when
    completeHolderOfBusinessId();

    // then
    verifyPickedUp(LATER_MESSAGE_KEY);
    verify(stateWriter, never())
        .appendFollowUpEvent(
            eq(MESSAGE_KEY), eq(MessageStartProcessInstanceRequestIntent.REQUESTED), any());
  }

  @Test
  void shouldPickUpMessageWithoutCorrelationKeyByBusinessId() {
    // given
    bufferMessage("");

    // when
    completeHolderOfBusinessId();

    // then
    verifyPickedUp();
  }

  @Test
  void shouldPickUpMessageIfOnlyOtherTenantHoldsLock() {
    // given
    bufferMessage("key");
    messageState.lockCorrelationKey(TENANT_B, PROCESS, KEY, 1L);

    // when
    behavior.correlateNextBufferedMessage(PROCESS, KEY, TENANT_A);

    // then
    verifyPickedUp();
  }

  @Test
  void shouldPickUpMessageIfOnlyLockWithoutTenantExists() {
    // given - such a lock doesn't say whether it blocks this tenant, so it is ignored as before
    bufferMessage("key");
    messageState.putActiveProcessInstance(PROCESS, KEY);

    // when
    behavior.correlateNextBufferedMessage(PROCESS, KEY, TENANT_A);

    // then
    verifyPickedUp();
  }

  @Test
  void shouldKeepFoundCorrelationKeyWhilePickingUpByBusinessId() {
    // given - the message picked up by business id has another correlation key
    bufferMessage("other-key");
    messageState.putProcessInstanceCorrelationKey(HOLDER_KEY, KEY);
    final var holder = mock(BpmnElementContext.class);
    when(holder.getProcessInstanceKey()).thenReturn(HOLDER_KEY);
    final var correlationKey = behavior.findCorrelationKey(holder).orElseThrow();

    // when
    completeHolderOfBusinessId();

    // then
    assertThat(bufferAsString(correlationKey)).isEqualTo("key");
  }

  private void completeHolderOfBusinessId() {
    final var context = mock(BpmnElementContext.class);
    when(context.getBpmnProcessId()).thenReturn(PROCESS);
    when(context.getTenantId()).thenReturn(TENANT_A);
    behavior.correlateNextBufferedMessagesOnCompletion(context, null, BUSINESS_ID);
  }

  private void verifyPickedUp() {
    verifyPickedUp(MESSAGE_KEY);
  }

  private void verifyPickedUp(final long messageKey) {
    verify(stateWriter)
        .appendFollowUpEvent(
            eq(messageKey), eq(MessageStartProcessInstanceRequestIntent.REQUESTED), any());
  }

  private void bufferMessage(final String correlationKey) {
    bufferMessage(MESSAGE_KEY, correlationKey);
  }

  private void bufferMessage(final long messageKey, final String correlationKey) {
    messageState.put(
        messageKey,
        new MessageRecord()
            .setName(MESSAGE_NAME)
            .setCorrelationKey(correlationKey)
            .setBusinessId(BUSINESS_ID)
            .setTenantId(TENANT_A)
            .setVariables(wrapString(""))
            .setTimeToLive(60_000L)
            .setDeadline(Long.MAX_VALUE));
  }

  private void deployProcessWithSubscription() {
    final var model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .startEvent("start")
            .message(MESSAGE_NAME)
            .endEvent()
            .done();
    processingState
        .getProcessState()
        .putProcess(
            PROCESS_DEFINITION_KEY,
            new ProcessRecord()
                .setBpmnProcessId(PROCESS)
                .setTenantId(TENANT_A)
                .setKey(PROCESS_DEFINITION_KEY)
                .setVersion(1)
                .setResourceName(wrapString("process.bpmn"))
                .setResource(wrapString(Bpmn.convertToString(model)))
                .setChecksum(wrapString("checksum")));
    processingState
        .getMessageStartEventSubscriptionState()
        .put(
            PROCESS_DEFINITION_KEY,
            new MessageStartEventSubscriptionRecord()
                .setTenantId(TENANT_A)
                .setBpmnProcessId(PROCESS)
                .setMessageName(wrapString(MESSAGE_NAME))
                .setStartEventId(wrapString("start"))
                .setProcessDefinitionKey(PROCESS_DEFINITION_KEY));
  }
}
