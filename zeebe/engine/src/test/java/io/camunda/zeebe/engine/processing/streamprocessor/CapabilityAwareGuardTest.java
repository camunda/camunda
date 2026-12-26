/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import static io.camunda.zeebe.test.util.TestUtil.waitUntil;
import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.engine.util.StreamProcessorRule;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageSubscriptionRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.MessageSubscriptionIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;

/** The command guard in {@code Engine#process} for a processor that declares its capability. */
public final class CapabilityAwareGuardTest {

  private static final int PARTITION_ID = 1;

  private final CapabilityCatalog capability = mock(CapabilityCatalog.class);
  private final AtomicBoolean enabled = new AtomicBoolean();
  private final EngineCapabilityGate gate = asked -> enabled.get();
  private final AtomicInteger processed = new AtomicInteger();

  @Rule
  public final StreamProcessorRule rule =
      new StreamProcessorRule(PARTITION_ID).withCapabilityGate(gate);

  {
    when(capability.getValue()).thenReturn(3);
    when(capability.toString()).thenReturn("TEST_CAPABILITY");
  }

  @Test
  public void shouldRejectACommandWhileTheCapabilityOfItsProcessorIsDisabled() {
    // given
    startProcessor();

    // when
    rule.writeCommand(MessageSubscriptionIntent.CREATE, subscription());

    // then the processor is not called and the command is rejected with the reason
    waitUntil(() -> rule.events().onlyMessageSubscriptionRecords().onlyRejections().count() == 1);
    final var rejection =
        rule.events().onlyMessageSubscriptionRecords().onlyRejections().findFirst().orElseThrow();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .isEqualTo(
            "Expected to process command 'MESSAGE_SUBSCRIPTION CREATE', but the capability"
                + " 'TEST_CAPABILITY' is not enabled in the cluster.");
    assertThat(processed).hasValue(0);
  }

  @Test
  public void shouldProcessACommandOnceTheCapabilityOfItsProcessorIsEnabled() {
    // given a command that was rejected
    startProcessor();
    rule.writeCommand(MessageSubscriptionIntent.CREATE, subscription());
    waitUntil(() -> rule.events().onlyMessageSubscriptionRecords().onlyRejections().count() == 1);

    // when
    enabled.set(true);
    rule.writeCommand(MessageSubscriptionIntent.CREATE, subscription());

    // then
    waitUntil(() -> processed.get() == 1);
  }

  @Test
  public void shouldProcessACommandOfAProcessorThatDeclaresNoCapability() {
    // given a gate that disables everything
    rule.startTypedStreamProcessor(
        (processors, context) ->
            processors.onCommand(
                ValueType.MESSAGE_SUBSCRIPTION,
                MessageSubscriptionIntent.CREATE,
                new TypedRecordProcessor<MessageSubscriptionRecord>() {
                  @Override
                  public void processRecord(final TypedRecord<MessageSubscriptionRecord> command) {
                    processed.incrementAndGet();
                  }
                }));

    // when
    rule.writeCommand(MessageSubscriptionIntent.CREATE, subscription());

    // then
    waitUntil(() -> processed.get() == 1);
  }

  private void startProcessor() {
    rule.startTypedStreamProcessor(
        (processors, context) ->
            processors.onCommand(
                ValueType.MESSAGE_SUBSCRIPTION,
                MessageSubscriptionIntent.CREATE,
                new CapabilityAwareProcessor()));
  }

  private static MessageSubscriptionRecord subscription() {
    return new MessageSubscriptionRecord()
        .setProcessInstanceKey(1L)
        .setElementInstanceKey(2L)
        .setProcessDefinitionKey(3L)
        .setBpmnProcessId(wrapString("process"))
        .setMessageKey(-1L)
        .setMessageName(wrapString("order canceled"))
        .setCorrelationKey(wrapString("order-123"))
        .setInterrupting(true);
  }

  private final class CapabilityAwareProcessor
      implements TypedRecordProcessor<MessageSubscriptionRecord>, CapabilityAware {

    @Override
    public CapabilityCatalog capability() {
      return capability;
    }

    @Override
    public void processRecord(final TypedRecord<MessageSubscriptionRecord> command) {
      processed.incrementAndGet();
    }
  }
}
