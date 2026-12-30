/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers.waitstate;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity.PendingChange;
import io.camunda.zeebe.exporter.common.waitstate.WaitStateEntry.WaitStateType;
import io.camunda.zeebe.exporter.common.waitstate.transformers.TimerBasedWaitStateTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ImmutableTimerRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.protocol.record.value.TimerRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end integration test for the timer wait-state handler produced by {@link
 * WaitStateHandlerBuilder} with {@link TimerBasedWaitStateTransformer}.
 *
 * <p>Validates: {@code TIMER.CREATED} writes the entry, {@code MIGRATED} upserts it, and {@code
 * TRIGGERED}/{@code CANCELED} remove it. Only intermediate catch event timers with a valid process
 * instance key are tracked.
 */
class TimerWaitStateHandlerTest {

  private static final String INDEX_NAME = "test-wait-state";
  private static final long RECORD_KEY = 999L;

  private final ProtocolFactory factory = new ProtocolFactory();
  private final ObjectMapper objectMapper = new ObjectMapper();

  private WaitStateHandler<TimerRecordValue> handler;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    handler =
        (WaitStateHandler<TimerRecordValue>)
            WaitStateHandlerBuilder.of(INDEX_NAME, objectMapper)
                .addTransformer(new TimerBasedWaitStateTransformer())
                .build()
                .iterator()
                .next();
  }

  @Test
  void shouldBuilderProduceExactlyOneHandler() {
    // when
    final var handlers =
        WaitStateHandlerBuilder.of(INDEX_NAME, objectMapper)
            .addTransformer(new TimerBasedWaitStateTransformer())
            .build();

    // then
    assertThat(handlers).singleElement().isInstanceOf(WaitStateHandler.class);
  }

  @Test
  void shouldCreateOnCreatedForProcessInstanceIntermediateCatchEvent() {
    // given — valid: processInstanceKey set, elementType is INTERMEDIATE_CATCH_EVENT
    final var created =
        timerRecord(TimerIntent.CREATED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when / then
    assertThat(pendingChangeOf(created)).isEqualTo(PendingChange.CREATE);
  }

  @Test
  void shouldRejectTimerStartEvents() {
    // given — processInstanceKey == -1 means a timer start event subscription (no process instance)
    final var created =
        timerRecord(TimerIntent.CREATED, -1L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var triggered =
        timerRecord(TimerIntent.TRIGGERED, -1L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when / then
    assertThat(pendingChangeOf(created)).isNull();
    assertThat(pendingChangeOf(triggered)).isNull();
  }

  @Test
  void shouldRejectBoundaryTimerEvents() {
    // given — boundary events interrupt the host element; they are not standalone wait states
    final var created = timerRecord(TimerIntent.CREATED, 200L, BpmnElementType.BOUNDARY_EVENT);
    final var triggered = timerRecord(TimerIntent.TRIGGERED, 200L, BpmnElementType.BOUNDARY_EVENT);

    // when / then
    assertThat(pendingChangeOf(created)).isNull();
    assertThat(pendingChangeOf(triggered)).isNull();
  }

  @Test
  void shouldUpdateOnMigratedAndCreateOnCreated() {
    // given
    final var migrated =
        timerRecord(TimerIntent.MIGRATED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var created =
        timerRecord(TimerIntent.CREATED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when / then
    assertThat(pendingChangeOf(migrated)).isEqualTo(PendingChange.UPDATE);
    assertThat(pendingChangeOf(created)).isEqualTo(PendingChange.CREATE);
  }

  @Test
  void shouldDeleteOnTriggeredAndCanceled() {
    // given
    final var triggered =
        timerRecord(TimerIntent.TRIGGERED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var canceled =
        timerRecord(TimerIntent.CANCELED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when / then
    assertThat(pendingChangeOf(triggered)).isEqualTo(PendingChange.DELETE);
    assertThat(pendingChangeOf(canceled)).isEqualTo(PendingChange.DELETE);
  }

  @Test
  void shouldWriteEntityWithTimerDetails() throws Exception {
    // given
    final var value =
        ImmutableTimerRecordValue.builder()
            .from(factory.generateObject(TimerRecordValue.class))
            .withDueDate(1_000_000L)
            .withRepetitions(2)
            .withElementType(BpmnElementType.INTERMEDIATE_CATCH_EVENT)
            .withTargetElementId("timer-catch")
            .withElementInstanceKey(300L)
            .withProcessInstanceKey(200L)
            .withRootProcessInstanceKey(100L)
            .withBpmnProcessId("my-process")
            .withTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
            .build();
    final var timerRecord =
        cast(
            factory.generateRecord(
                ValueType.TIMER,
                r ->
                    r.withKey(RECORD_KEY)
                        .withRecordType(RecordType.EVENT)
                        .withIntent(TimerIntent.CREATED)
                        .withValue(value)));
    final var entity = handler.createNewEntity(String.valueOf(RECORD_KEY));

    // when
    handler.updateEntity(timerRecord, entity);

    // then
    assertThat(entity.getElementId()).isEqualTo("timer-catch");
    assertThat(entity.getElementInstanceKey()).isEqualTo(300L);
    assertThat(entity.getProcessInstanceKey()).isEqualTo(200L);
    assertThat(entity.getRootProcessInstanceKey()).isEqualTo(100L);
    assertThat(entity.getWaitStateType()).isEqualTo(WaitStateType.TIMER.name());

    // then — timer-specific details serialised as JSON
    final var details = objectMapper.readTree(entity.getDetails());
    assertThat(details.get("dueDate").longValue()).isEqualTo(1_000_000L);
    assertThat(details.get("repetitions").intValue()).isEqualTo(2);
  }

  @Test
  void shouldUseTheSameDocumentIdForCreateAndRemoval() {
    // given
    final var created =
        timerRecord(TimerIntent.CREATED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var triggered =
        timerRecord(TimerIntent.TRIGGERED, 200L, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when
    final var createIds = handler.generateIds(created);
    final var removeIds = handler.generateIds(triggered);

    // then — same stable document id (record key) used for write and delete
    assertThat(createIds).containsExactly(String.valueOf(RECORD_KEY));
    assertThat(removeIds).containsExactly(String.valueOf(RECORD_KEY));
  }

  @SuppressWarnings("unchecked")
  private Record<TimerRecordValue> timerRecord(
      final TimerIntent intent, final long processInstanceKey, final BpmnElementType elementType) {
    final var value =
        ImmutableTimerRecordValue.builder()
            .from(factory.generateObject(TimerRecordValue.class))
            .withProcessInstanceKey(processInstanceKey)
            .withRootProcessInstanceKey(processInstanceKey == -1L ? -1L : 100L)
            .withBpmnProcessId(processInstanceKey == -1L ? "" : "my-process")
            .withElementType(elementType)
            .build();
    return (Record<TimerRecordValue>)
        (Record<? extends RecordValue>)
            factory.generateRecord(
                ValueType.TIMER,
                r ->
                    r.withKey(RECORD_KEY)
                        .withRecordType(RecordType.EVENT)
                        .withIntent(intent)
                        .withValue(value));
  }

  private @Nullable PendingChange pendingChangeOf(final Record<TimerRecordValue> record) {
    if (!handler.handlesRecord(record)) {
      return null;
    }
    final var entity = handler.createNewEntity(String.valueOf(record.getKey()));
    handler.updateEntity(record, entity);
    return entity.getPendingChange();
  }

  @SuppressWarnings("unchecked")
  private static Record<TimerRecordValue> cast(final Record<? extends RecordValue> record) {
    return (Record<TimerRecordValue>) record;
  }
}
