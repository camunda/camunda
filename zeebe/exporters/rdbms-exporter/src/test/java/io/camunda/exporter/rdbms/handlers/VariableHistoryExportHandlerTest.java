/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.service.VariableHistoryWriter;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationCategory;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.exporter.common.auditlog.AuditLogConfiguration;
import io.camunda.zeebe.exporter.common.auditlog.AuditLogConfiguration.ActorAuditLogConfiguration;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.ImmutableAgent;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.ImmutableVariableRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableVariableSourceValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

class VariableHistoryExportHandlerTest {

  private static final int PARTITION_ID = 3;
  private static final Map<String, Object> USER = Map.of(Authorization.AUTHORIZED_USERNAME, "demo");
  private static final Map<String, Object> CLIENT =
      Map.of(Authorization.AUTHORIZED_CLIENT_ID, "billing-client");

  private final ProtocolFactory factory = new ProtocolFactory();
  private final VariableHistoryWriter writer = mock(VariableHistoryWriter.class);
  private final VariableHistoryExportHandler underTest =
      new VariableHistoryExportHandler(writer, new AuditLogConfiguration());

  /** A variable value from an API call, with the random fields of the factory. */
  private ImmutableVariableRecordValue.Builder variable() {
    return ImmutableVariableRecordValue.builder()
        .from(factory.generateObject(VariableRecordValue.class))
        .withSource(
            ImmutableVariableSourceValue.builder().withType(VariableOperationType.API).build());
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

  private VariableHistoryDbModel exported(final Record<VariableRecordValue> record) {
    underTest.export(record);
    final var captor = ArgumentCaptor.forClass(VariableHistoryDbModel.class);
    verify(writer).create(captor.capture());
    return captor.getValue();
  }

  @ParameterizedTest
  @EnumSource(
      value = VariableIntent.class,
      names = {"CREATED", "UPDATED"})
  void shouldExportACreatedOrUpdatedChangeOfAUser(final VariableIntent intent) {
    // given
    final var record = record(intent, USER);

    // when
    final var canExport = underTest.canExport(record);

    // then
    assertThat(canExport).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = VariableIntent.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"CREATED", "UPDATED"})
  void shouldNotExportOtherIntents(final VariableIntent intent) {
    // given
    final var record = record(intent, USER);

    // when
    final var canExport = underTest.canExport(record);

    // then
    assertThat(canExport).isFalse();
  }

  @Test
  void shouldNotExportAChangeOfAClientWithTheDefaultSections() {
    // given
    final var record = record(VariableIntent.CREATED, CLIENT);

    // when
    final var canExport = underTest.canExport(record);

    // then
    assertThat(canExport).isFalse();
  }

  @Test
  void shouldNotExportAChangeOfTheEngineWithTheDefaultSections() {
    // given
    final var value =
        variable()
            .withSource(
                ImmutableVariableSourceValue.builder()
                    .withType(VariableOperationType.INPUT_MAPPING)
                    .build())
            .build();

    // when / then
    assertThat(underTest.canExport(record(VariableIntent.CREATED, value, USER, 100L))).isFalse();
  }

  @Test
  void shouldExportAChangeOfTheEngineWhenItsSectionSelectsIt() {
    // given
    final var engine =
        ActorAuditLogConfiguration.logNone()
            .setCategories(Set.of(AuditLogOperationCategory.DEPLOYED_RESOURCES));
    final var handler =
        new VariableHistoryExportHandler(writer, new AuditLogConfiguration().setEngine(engine));
    final var value =
        variable()
            .withSource(
                ImmutableVariableSourceValue.builder()
                    .withType(VariableOperationType.INPUT_MAPPING)
                    .build())
            .build();

    // when / then
    assertThat(handler.canExport(record(VariableIntent.CREATED, value, USER, 100L))).isTrue();
  }

  @Test
  void shouldMapTheRecordToTheRow() {
    // given
    final var source =
        ImmutableVariableSourceValue.builder()
            .withType(VariableOperationType.JOB_COMPLETION)
            .withElementInstanceKey(55L)
            .withElementId("review")
            .build();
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
            .withStorageOrdinal(5)
            .withSource(source)
            .build();
    final var record =
        ImmutableRecord.<VariableRecordValue>builder()
            .from(record(VariableIntent.UPDATED, value, USER, 100L))
            .withAgent(ImmutableAgent.builder().withElementId("support-agent").build())
            .build();

    // when
    final var row = exported(record);

    // then
    assertThat(row.variableHistoryItemKey())
        .isEqualTo(Protocol.encodePartitionId(PARTITION_ID, 100L));
    assertThat(row.variableKey()).isEqualTo(record.getKey());
    assertThat(row.name()).isEqualTo("approved");
    assertThat(row.value()).isEqualTo("true");
    assertThat(row.fullValue()).isNull();
    assertThat(row.isPreview()).isFalse();
    assertThat(row.scopeKey()).isEqualTo(10L);
    assertThat(row.processInstanceKey()).isEqualTo(11L);
    assertThat(row.rootProcessInstanceKey()).isEqualTo(12L);
    assertThat(row.processDefinitionKey()).isEqualTo(13L);
    assertThat(row.processDefinitionId()).isEqualTo("order-process");
    assertThat(row.tenantId()).isEqualTo("tenant-a");
    assertThat(row.timestamp())
        .isEqualTo(
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(1_700_000_000_123L), ZoneOffset.UTC));
    assertThat(row.operationType()).isEqualTo(VariableHistoryItemOperationType.UPDATE);
    assertThat(row.variableOperationType())
        .isEqualTo(VariableHistoryItemVariableOperationType.JOB_COMPLETION);
    assertThat(row.elementInstanceKey()).isEqualTo(55L);
    assertThat(row.elementId()).isEqualTo("review");
    assertThat(row.actorType()).isEqualTo(VariableHistoryItemActorType.USER);
    assertThat(row.actorId()).isEqualTo("demo");
    assertThat(row.storageOrdinal()).isEqualTo(5);
    assertThat(row.agentElementId()).isEqualTo("support-agent");
    assertThat(row.itemIndex()).isNull();
  }

  @Test
  void shouldWriteTwoChangesOfOneVariableAsTwoRowsWithOrderedKeys() {
    // given two events of one variable, one log position apart
    final var value = variable().build();

    // when
    underTest.export(record(VariableIntent.CREATED, value, USER, 100L));
    underTest.export(record(VariableIntent.UPDATED, value, USER, 101L));

    // then
    final var captor = ArgumentCaptor.forClass(VariableHistoryDbModel.class);
    verify(writer, times(2)).create(captor.capture());
    final var rows = captor.getAllValues();
    assertThat(rows.get(1).variableKey()).isEqualTo(rows.get(0).variableKey());
    assertThat(rows.get(1).variableHistoryItemKey())
        .isGreaterThan(rows.get(0).variableHistoryItemKey());
  }

  @Test
  void shouldWriteAnEventFromBeforeTheUpgradeWithoutCausingElement() {
    // given the protocol reports a missing causing element as -1 and an empty string
    final var source =
        ImmutableVariableSourceValue.builder()
            .withType(VariableOperationType.API)
            .withElementInstanceKey(-1L)
            .withElementId("")
            .build();
    final var record =
        record(VariableIntent.CREATED, variable().withSource(source).build(), USER, 100L);

    // when
    final var row = exported(record);

    // then
    assertThat(row.elementInstanceKey()).isNull();
    assertThat(row.elementId()).isNull();
  }

  @Test
  void shouldWriteTheLocalValuesOfAUserTaskCompletionAsUserTaskCompletionOfTheUser() {
    // given
    final var value =
        variable()
            .withSource(
                ImmutableVariableSourceValue.builder()
                    .withType(VariableOperationType.USER_TASK_COMPLETION_LOCAL)
                    .build())
            .build();

    // when
    final var row = exported(record(VariableIntent.CREATED, value, USER, 100L));

    // then
    assertThat(row.variableOperationType())
        .isEqualTo(VariableHistoryItemVariableOperationType.USER_TASK_COMPLETION);
    assertThat(row.actorType()).isEqualTo(VariableHistoryItemActorType.USER);
    assertThat(row.actorId()).isEqualTo("demo");
  }

  @Test
  void shouldWriteTheOutputMappingOfAUserTaskCompletionAsOutputMappingOfTheEngine() {
    // given
    final var value =
        variable()
            .withSource(
                ImmutableVariableSourceValue.builder()
                    .withType(VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING)
                    .build())
            .build();

    // when
    final var row = exported(record(VariableIntent.CREATED, value, USER, 100L));

    // then
    assertThat(row.variableOperationType())
        .isEqualTo(VariableHistoryItemVariableOperationType.OUTPUT_MAPPING);
    assertThat(row.actorType()).isEqualTo(VariableHistoryItemActorType.ENGINE);
    assertThat(row.actorId()).isNull();
  }

  @Test
  void shouldWriteOnlyTheFilledItemOfAnOutputCollectionAndItsIndex() {
    // given the engine fills the item at index 1
    final var value =
        variable()
            .withValue("[null,\"b\",null]")
            .withSource(
                ImmutableVariableSourceValue.builder()
                    .withType(VariableOperationType.MULTI_INSTANCE_OUTPUT_COLLECTION)
                    .withItemIndex(1)
                    .build())
            .build();

    // when
    final var row = exported(record(VariableIntent.UPDATED, value, USER, 100L));

    // then
    assertThat(row.value()).isEqualTo("\"b\"");
    assertThat(row.itemIndex()).isEqualTo(1);
  }

  @Test
  void shouldGiveALargeValueToTheWriterWhole() {
    // given the writer cuts to the limits of the database, so the handler must not cut
    final var largeValue = "\"" + "x".repeat(100_000) + "\"";
    final var value = variable().withValue(largeValue).build();

    // when
    final var row = exported(record(VariableIntent.CREATED, value, USER, 100L));

    // then
    assertThat(row.value()).isEqualTo(largeValue);
    assertThat(row.fullValue()).isNull();
    assertThat(row.isPreview()).isFalse();
  }
}
