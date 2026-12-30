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
import io.camunda.zeebe.exporter.common.waitstate.transformers.SignalBasedWaitStateTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.SignalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ImmutableSignalSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.SignalSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end integration test for the signal-subscription wait-state handler produced by {@link
 * WaitStateHandlerBuilder} with {@link SignalBasedWaitStateTransformer}.
 *
 * <p>Validates: {@code SIGNAL_SUBSCRIPTION.CREATED} writes the entry, {@code MIGRATED} upserts it,
 * and {@code DELETED} removes it. Only {@link BpmnElementType#INTERMEDIATE_CATCH_EVENT}
 * subscriptions are tracked — start and boundary event subscriptions are skipped.
 */
class SignalWaitStateHandlerTest {

  private static final String INDEX_NAME = "test-wait-state";
  private static final long RECORD_KEY = 999L;

  private final ProtocolFactory factory = new ProtocolFactory();
  private final ObjectMapper objectMapper = new ObjectMapper();

  private WaitStateHandler<SignalSubscriptionRecordValue> handler;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    handler =
        (WaitStateHandler<SignalSubscriptionRecordValue>)
            WaitStateHandlerBuilder.of(INDEX_NAME, objectMapper)
                .addTransformer(new SignalBasedWaitStateTransformer())
                .build()
                .iterator()
                .next();
  }

  @Test
  void shouldBuilderProduceExactlyOneHandler() {
    // when
    final var handlers =
        WaitStateHandlerBuilder.of(INDEX_NAME, objectMapper)
            .addTransformer(new SignalBasedWaitStateTransformer())
            .build();

    // then
    assertThat(handlers).singleElement().isInstanceOf(WaitStateHandler.class);
  }

  @Test
  void shouldCreateOnCreatedForIntermediateCatchEventOnly() {
    // given
    final var catchEventCreated =
        record(SignalSubscriptionIntent.CREATED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var startEventCreated =
        record(SignalSubscriptionIntent.CREATED, BpmnElementType.START_EVENT);
    final var boundaryEventCreated =
        record(SignalSubscriptionIntent.CREATED, BpmnElementType.BOUNDARY_EVENT);

    // when / then
    assertThat(pendingChangeOf(catchEventCreated)).isEqualTo(PendingChange.CREATE);
    assertThat(pendingChangeOf(startEventCreated)).isNull();
    assertThat(pendingChangeOf(boundaryEventCreated)).isNull();
  }

  @Test
  void shouldRejectStartAndBoundaryEventSubscriptions() {
    // given — start events have no process instance context; boundary events are interrupts
    final var startDeleted = record(SignalSubscriptionIntent.DELETED, BpmnElementType.START_EVENT);
    final var boundaryDeleted =
        record(SignalSubscriptionIntent.DELETED, BpmnElementType.BOUNDARY_EVENT);
    final var startMigrated =
        record(SignalSubscriptionIntent.MIGRATED, BpmnElementType.START_EVENT);

    // when / then
    assertThat(pendingChangeOf(startDeleted)).isNull();
    assertThat(pendingChangeOf(boundaryDeleted)).isNull();
    assertThat(pendingChangeOf(startMigrated)).isNull();
  }

  @Test
  void shouldUpdateOnMigratedAndCreateOnCreated() {
    // given
    final var migrated =
        record(SignalSubscriptionIntent.MIGRATED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var created =
        record(SignalSubscriptionIntent.CREATED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when / then
    assertThat(pendingChangeOf(migrated)).isEqualTo(PendingChange.UPDATE);
    assertThat(pendingChangeOf(created)).isEqualTo(PendingChange.CREATE);
  }

  @Test
  void shouldDeleteOnDeletedOnly() {
    // given — signal subscriptions have only one removal intent (no "correlation" concept)
    final var deleted =
        record(SignalSubscriptionIntent.DELETED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var created =
        record(SignalSubscriptionIntent.CREATED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when / then
    assertThat(pendingChangeOf(deleted)).isEqualTo(PendingChange.DELETE);
    assertThat(pendingChangeOf(created)).isEqualTo(PendingChange.CREATE);
  }

  @Test
  void shouldWriteEntityWithSignalDetails() throws Exception {
    // given
    final var value =
        ImmutableSignalSubscriptionRecordValue.builder()
            .from(factory.generateObject(SignalSubscriptionRecordValue.class))
            .withSignalName("order-confirmed")
            .withBpmnElementType(BpmnElementType.INTERMEDIATE_CATCH_EVENT)
            .withCatchEventId("signal-catch")
            .withCatchEventInstanceKey(300L)
            .withProcessInstanceKey(200L)
            .withRootProcessInstanceKey(100L)
            .withBpmnProcessId("my-process")
            .withTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
            .build();
    final var signalRecord =
        cast(
            factory.generateRecord(
                ValueType.SIGNAL_SUBSCRIPTION,
                r ->
                    r.withKey(RECORD_KEY)
                        .withRecordType(RecordType.EVENT)
                        .withIntent(SignalSubscriptionIntent.CREATED)
                        .withValue(value)));
    final var entity = handler.createNewEntity(String.valueOf(RECORD_KEY));

    // when
    handler.updateEntity(signalRecord, entity);

    // then
    assertThat(entity.getElementId()).isEqualTo("signal-catch");
    assertThat(entity.getElementInstanceKey()).isEqualTo(300L);
    assertThat(entity.getProcessInstanceKey()).isEqualTo(200L);
    assertThat(entity.getRootProcessInstanceKey()).isEqualTo(100L);
    assertThat(entity.getWaitStateType()).isEqualTo(WaitStateType.SIGNAL.name());

    // then — signal-specific details serialised as JSON
    final var details = objectMapper.readTree(entity.getDetails());
    assertThat(details.get("signalName").textValue()).isEqualTo("order-confirmed");
  }

  @Test
  void shouldUseTheSameDocumentIdForCreateAndRemoval() {
    // given
    final var created =
        record(SignalSubscriptionIntent.CREATED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);
    final var deleted =
        record(SignalSubscriptionIntent.DELETED, BpmnElementType.INTERMEDIATE_CATCH_EVENT);

    // when
    final var createIds = handler.generateIds(created);
    final var removeIds = handler.generateIds(deleted);

    // then — same stable document id (record key) used for write and delete
    assertThat(createIds).containsExactly(String.valueOf(RECORD_KEY));
    assertThat(removeIds).containsExactly(String.valueOf(RECORD_KEY));
  }

  @SuppressWarnings("unchecked")
  private Record<SignalSubscriptionRecordValue> record(
      final SignalSubscriptionIntent intent, final BpmnElementType elementType) {
    final var value =
        ImmutableSignalSubscriptionRecordValue.builder()
            .from(factory.generateObject(SignalSubscriptionRecordValue.class))
            .withProcessInstanceKey(200L)
            .withRootProcessInstanceKey(100L)
            .withBpmnProcessId("my-process")
            .withBpmnElementType(elementType)
            .build();
    return (Record<SignalSubscriptionRecordValue>)
        (Record<? extends RecordValue>)
            factory.generateRecord(
                ValueType.SIGNAL_SUBSCRIPTION,
                r ->
                    r.withKey(RECORD_KEY)
                        .withRecordType(RecordType.EVENT)
                        .withIntent(intent)
                        .withValue(value));
  }

  private @Nullable PendingChange pendingChangeOf(
      final Record<SignalSubscriptionRecordValue> record) {
    if (!handler.handlesRecord(record)) {
      return null;
    }
    final var entity = handler.createNewEntity(String.valueOf(record.getKey()));
    handler.updateEntity(record, entity);
    return entity.getPendingChange();
  }

  @SuppressWarnings("unchecked")
  private static Record<SignalSubscriptionRecordValue> cast(
      final Record<? extends RecordValue> record) {
    return (Record<SignalSubscriptionRecordValue>) record;
  }
}
