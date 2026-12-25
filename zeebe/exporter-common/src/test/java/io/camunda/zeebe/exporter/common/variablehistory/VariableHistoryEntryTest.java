/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.common.variablehistory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.ImmutableAgent;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.ImmutableVariableRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class VariableHistoryEntryTest {

  private static final Logger LOG = LoggerFactory.getLogger(VariableHistoryEntryTest.class);

  private static final int PARTITION_ID = 3;
  private static final Map<String, Object> USER = Map.of(Authorization.AUTHORIZED_USERNAME, "demo");
  private static final Map<String, Object> CLIENT =
      Map.of(Authorization.AUTHORIZED_CLIENT_ID, "billing-client");
  private static final Map<String, Object> ANONYMOUS =
      Map.of(Authorization.AUTHORIZED_ANONYMOUS_USER, true);

  private final ProtocolFactory factory = new ProtocolFactory();

  /** A variable value from an API call, with the random fields of the factory. */
  private ImmutableVariableRecordValue.Builder variable() {
    return ImmutableVariableRecordValue.builder()
        .from(factory.generateObject(VariableRecordValue.class))
        .withSource(new VariableSourceRecord().setType(VariableOperationType.API));
  }

  private Record<VariableRecordValue> record(
      final VariableIntent intent,
      final VariableRecordValue value,
      final Map<String, Object> authorizations,
      final long position) {
    // the factory seeds a random agent, so the record is built here and has no agent unless the
    // test sets one
    return ImmutableRecord.<VariableRecordValue>builder()
        .withValueType(ValueType.VARIABLE)
        .withIntent(intent)
        .withPartitionId(PARTITION_ID)
        .withPosition(position)
        .withKey(value.getScopeKey() + 1)
        .withTimestamp(1_700_000_000_123L)
        .withAuthorizations(authorizations)
        .withValue(value)
        .build();
  }

  private Record<VariableRecordValue> record(
      final VariableIntent intent, final Map<String, Object> authorizations) {
    return record(intent, variable().build(), authorizations, 100L);
  }

  @Test
  void shouldMapTheRecordToTheEntry() {
    // given
    final var source =
        new VariableSourceRecord()
            .setType(VariableOperationType.JOB_COMPLETION)
            .setElementInstanceKey(55L)
            .setElementId("review");
    final var value =
        variable()
            .withName("approved")
            .withValue("true")
            .withScopeKey(10L)
            .withProcessInstanceKey(11L)
            .withRootProcessInstanceKey(12L)
            .withProcessDefinitionKey(13L)
            .withBpmnProcessId("order-process")
            .withTenantId("tenant-a")
            .withSource(source)
            .build();
    final var record = record(VariableIntent.UPDATED, value, USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.variableKey()).isEqualTo(record.getKey());
    assertThat(entry.name()).isEqualTo("approved");
    assertThat(entry.value()).isEqualTo("true");
    assertThat(entry.itemIndex()).isNull();
    assertThat(entry.scopeKey()).isEqualTo(10L);
    assertThat(entry.processInstanceKey()).isEqualTo(11L);
    assertThat(entry.rootProcessInstanceKey()).isEqualTo(12L);
    assertThat(entry.processDefinitionKey()).isEqualTo(13L);
    assertThat(entry.processDefinitionId()).isEqualTo("order-process");
    assertThat(entry.tenantId()).isEqualTo("tenant-a");
    assertThat(entry.timestamp())
        .isEqualTo(
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(1_700_000_000_123L), ZoneOffset.UTC));
    assertThat(entry.operationType()).isEqualTo(VariableHistoryItemOperationType.UPDATE);
    assertThat(entry.variableOperationType())
        .isEqualTo(VariableHistoryItemVariableOperationType.JOB_COMPLETION);
    assertThat(entry.elementInstanceKey()).isEqualTo(55L);
    assertThat(entry.elementId()).isEqualTo("review");
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.USER);
    assertThat(entry.actorId()).isEqualTo("demo");
    assertThat(entry.agentElementId()).isNull();
  }

  @Test
  void shouldEncodeThePartitionAndThePositionInTheItemKey() {
    // given
    final var record = record(VariableIntent.CREATED, variable().build(), USER, 4242L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.variableHistoryItemKey())
        .isEqualTo(Protocol.encodePartitionId(PARTITION_ID, 4242L));
  }

  @Test
  void shouldGiveTwoChangesOfOneVariableDistinctAndOrderedKeys() {
    // given two events of one variable, one log position apart
    final var value = variable().build();
    final var first = record(VariableIntent.CREATED, value, USER, 100L);
    final var second = record(VariableIntent.UPDATED, value, USER, 101L);

    // when
    final var firstEntry = VariableHistoryEntry.of(first, LOG);
    final var secondEntry = VariableHistoryEntry.of(second, LOG);

    // then
    assertThat(secondEntry.variableKey()).isEqualTo(firstEntry.variableKey());
    assertThat(secondEntry.variableHistoryItemKey())
        .isGreaterThan(firstEntry.variableHistoryItemKey());
  }

  @Test
  void shouldMapCreatedToCreateAndUpdatedToUpdate() {
    // when
    final var created = VariableHistoryEntry.of(record(VariableIntent.CREATED, USER), LOG);
    final var updated = VariableHistoryEntry.of(record(VariableIntent.UPDATED, USER), LOG);

    // then
    assertThat(created.operationType()).isEqualTo(VariableHistoryItemOperationType.CREATE);
    assertThat(updated.operationType()).isEqualTo(VariableHistoryItemOperationType.UPDATE);
  }

  @Test
  void shouldKeepALargeValueWhole() {
    // given the entry does not cut, each store cuts to its own limit
    final var largeValue = "\"" + "x".repeat(100_000) + "\"";
    final var record =
        record(VariableIntent.CREATED, variable().withValue(largeValue).build(), USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.value()).isEqualTo(largeValue);
  }

  @ParameterizedTest
  @EnumSource(
      value = VariableOperationType.class,
      names = {"MULTI_INSTANCE_OUTPUT_COLLECTION", "AD_HOC_SUB_PROCESS_OUTPUT_COLLECTION"})
  void shouldGiveOnlyTheFilledItemOfAnOutputCollectionAndItsIndex(
      final VariableOperationType type) {
    // given the engine fills the item at index 1
    final var value =
        variable()
            .withValue("[null,\"b\",null]")
            .withSource(new VariableSourceRecord().setType(type).setItemIndex(1))
            .build();
    final var record = record(VariableIntent.UPDATED, value, USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.value()).isEqualTo("\"b\"");
    assertThat(entry.itemIndex()).isEqualTo(1);
  }

  @Test
  void shouldGiveTheWholeListOfAnUpdateWithoutAnItemIndex() {
    // given
    final var value =
        variable()
            .withValue("[null,\"b\",null]")
            .withSource(new VariableSourceRecord().setType(VariableOperationType.API))
            .build();
    final var record = record(VariableIntent.UPDATED, value, USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.value()).isEqualTo("[null,\"b\",null]");
    assertThat(entry.itemIndex()).isNull();
  }

  @Test
  void shouldGiveAnEventFromBeforeTheUpgradeWithoutCausingElement() {
    // given the protocol reports a missing causing element as -1 and an empty string
    final var source =
        new VariableSourceRecord()
            .setType(VariableOperationType.API)
            .setElementInstanceKey(-1L)
            .setElementId("");
    final var record =
        record(VariableIntent.CREATED, variable().withSource(source).build(), USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.elementInstanceKey()).isNull();
    assertThat(entry.elementId()).isNull();
  }

  @Test
  void shouldGiveTheDefaultTenantWhenTheRecordHasNone() {
    // given
    final var record =
        record(VariableIntent.CREATED, variable().withTenantId("").build(), USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.tenantId()).isEqualTo("<default>");
  }

  @Test
  void shouldNotGiveTheRootProcessInstanceWhenTheRecordHasNone() {
    // given
    final var record =
        record(
            VariableIntent.CREATED, variable().withRootProcessInstanceKey(-1L).build(), USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.rootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldGiveTheStorageOrdinalOfAnOrdinalControlledRecord() {
    // given
    final var record =
        record(VariableIntent.CREATED, variable().withStorageOrdinal(5).build(), USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.storageOrdinal()).isEqualTo(5);
  }

  @ParameterizedTest
  @ValueSource(
      ints = {StorageOrdinalRelated.MAIN_INDEX, StorageOrdinalRelated.NOT_ORDINAL_CONTROLLED})
  void shouldNotGiveAStorageOrdinalWithoutOrdinalControl(final int storageOrdinal) {
    // given
    final var record =
        record(
            VariableIntent.CREATED,
            variable().withStorageOrdinal(storageOrdinal).build(),
            USER,
            100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.storageOrdinal()).isNull();
  }

  @Test
  void shouldGiveAClientAsClientActor() {
    // when
    final var entry = VariableHistoryEntry.of(record(VariableIntent.CREATED, CLIENT), LOG);

    // then
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.CLIENT);
    assertThat(entry.actorId()).isEqualTo("billing-client");
  }

  @Test
  void shouldGiveTheEngineAsActorWithoutIdentity() {
    // given
    final var value =
        variable()
            .withSource(new VariableSourceRecord().setType(VariableOperationType.INPUT_MAPPING))
            .build();
    final var record = record(VariableIntent.CREATED, value, USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.ENGINE);
    assertThat(entry.actorId()).isNull();
  }

  @Test
  void shouldGiveAnAnonymousChangeAsUnknownActor() {
    // given an anonymous change is not recorded, but mapping it keeps a mistake from blocking
    final var record = record(VariableIntent.CREATED, ANONYMOUS);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.UNKNOWN);
  }

  @Test
  void shouldGiveTheAgentElementOfAUserActingForAnAgent() {
    // given
    final var record =
        ImmutableRecord.<VariableRecordValue>builder()
            .from(record(VariableIntent.CREATED, USER))
            .withAgent(ImmutableAgent.builder().withElementId("support-agent").build())
            .build();

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.USER);
    assertThat(entry.agentElementId()).isEqualTo("support-agent");
  }

  @Test
  void shouldGiveTheLocalValuesOfAUserTaskCompletionAsUserTaskCompletionOfTheUser() {
    // given
    final var value =
        variable()
            .withSource(
                new VariableSourceRecord()
                    .setType(VariableOperationType.USER_TASK_COMPLETION_LOCAL))
            .build();
    final var record = record(VariableIntent.CREATED, value, USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.variableOperationType())
        .isEqualTo(VariableHistoryItemVariableOperationType.USER_TASK_COMPLETION);
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.USER);
    assertThat(entry.actorId()).isEqualTo("demo");
  }

  @Test
  void shouldGiveTheOutputMappingOfAUserTaskCompletionAsOutputMappingOfTheEngine() {
    // given
    final var value =
        variable()
            .withSource(
                new VariableSourceRecord()
                    .setType(VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING))
            .build();
    final var record = record(VariableIntent.CREATED, value, USER, 100L);

    // when
    final var entry = VariableHistoryEntry.of(record, LOG);

    // then
    assertThat(entry.variableOperationType())
        .isEqualTo(VariableHistoryItemVariableOperationType.OUTPUT_MAPPING);
    assertThat(entry.actorType()).isEqualTo(VariableHistoryItemActorType.ENGINE);
    assertThat(entry.actorId()).isNull();
  }

  @ParameterizedTest
  @EnumSource(VariableOperationType.class)
  void shouldMapEveryOperationTypeWithoutFailing(final VariableOperationType type) {
    // given a type without a search enum value would fail the export of the whole partition
    final var value = variable().withSource(new VariableSourceRecord().setType(type)).build();
    final var record = record(VariableIntent.CREATED, value, USER, 100L);

    // when / then
    assertThatCode(() -> VariableHistoryEntry.of(record, LOG)).doesNotThrowAnyException();
  }
}
