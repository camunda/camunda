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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.service.CaseWriter;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

class CaseExportHandlerTest {

  private final ProtocolFactory factory = new ProtocolFactory();
  private final CaseWriter caseWriter = mock(CaseWriter.class);
  private final CaseExportHandler handler = new CaseExportHandler(caseWriter);

  @ParameterizedTest
  @EnumSource(
      value = CaseIntent.class,
      names = {
        "CREATED",
        "BUSINESS_ID_ASSIGNED",
        "MIGRATED",
        "SUSPENDED",
        "RESUMED",
        "COMPLETED",
        "TERMINATED"
      })
  void shouldExportIntent(final CaseIntent intent) {
    // given
    final Record<CaseRecordValue> record =
        factory.generateRecord(ValueType.CASE, r -> r.withIntent(intent));

    // when - then
    assertThat(handler.canExport(record)).isTrue();
  }

  @Test
  void shouldNotExportOtherValueType() {
    // given
    final Record<CaseRecordValue> record =
        factory.generateRecord(ValueType.CASE_STAGE, r -> r.withIntent(CaseStageIntent.CREATED));

    // when - then
    assertThat(handler.canExport(record)).isFalse();
  }

  @Test
  void shouldCreateCaseOnCreated() {
    // given
    final var value =
        ImmutableCaseRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseRecordValue.class))
            .withState(CaseLifecycleState.ACTIVE)
            .withBusinessId("business-1")
            .withTitle("")
            .build();
    final Record<CaseRecordValue> record =
        factory.generateRecord(
            ValueType.CASE,
            r -> r.withIntent(CaseIntent.CREATED).withValue(value).withPartitionId(3));

    // when
    handler.export(record);

    // then
    verify(caseWriter)
        .create(
            new CaseDbModel(
                value.getCaseKey(),
                value.getProcessInstanceKey(),
                value.getProcessInstanceKey(),
                value.getBpmnProcessId(),
                value.getTenantId(),
                "business-1",
                null,
                CaseState.ACTIVE,
                3));
    verifyNoMoreInteractions(caseWriter);
  }

  @Test
  void shouldStoreEmptyBusinessIdAsNullOnCreated() {
    // given
    final var value =
        ImmutableCaseRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseRecordValue.class))
            .withState(CaseLifecycleState.ACTIVE)
            .withBusinessId("")
            .build();
    final Record<CaseRecordValue> record =
        factory.generateRecord(
            ValueType.CASE, r -> r.withIntent(CaseIntent.CREATED).withValue(value));

    // when
    handler.export(record);

    // then
    final var captor = ArgumentCaptor.forClass(CaseDbModel.class);
    verify(caseWriter).create(captor.capture());
    assertThat(captor.getValue().businessId()).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "SUSPENDED, SUSPENDED",
    "RESUMED, ACTIVE",
    "COMPLETED, COMPLETED",
    "TERMINATED, TERMINATED"
  })
  void shouldUpdateStateOnLifecycleIntent(
      final CaseIntent intent, final CaseLifecycleState lifecycleState) {
    // given
    final var value =
        ImmutableCaseRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseRecordValue.class))
            .withState(lifecycleState)
            .build();
    final Record<CaseRecordValue> record =
        factory.generateRecord(ValueType.CASE, r -> r.withIntent(intent).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter).updateState(value.getCaseKey(), CaseState.valueOf(lifecycleState.name()));
    verifyNoMoreInteractions(caseWriter);
  }

  @Test
  void shouldUpdateBusinessIdOnBusinessIdAssigned() {
    // given
    final var value =
        ImmutableCaseRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseRecordValue.class))
            .withBusinessId("business-2")
            .build();
    final Record<CaseRecordValue> record =
        factory.generateRecord(
            ValueType.CASE, r -> r.withIntent(CaseIntent.BUSINESS_ID_ASSIGNED).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter).updateBusinessId(value.getCaseKey(), "business-2");
    verifyNoMoreInteractions(caseWriter);
  }

  @Test
  void shouldNormalizeEmptyBusinessIdToNull() {
    // given
    final var value =
        ImmutableCaseRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseRecordValue.class))
            .withBusinessId("")
            .build();
    final Record<CaseRecordValue> record =
        factory.generateRecord(
            ValueType.CASE, r -> r.withIntent(CaseIntent.BUSINESS_ID_ASSIGNED).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter).updateBusinessId(value.getCaseKey(), null);
    verifyNoMoreInteractions(caseWriter);
  }

  @Test
  void shouldUpdateProcessDefinitionIdOnMigrated() {
    // given
    final var value =
        ImmutableCaseRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseRecordValue.class))
            .withBpmnProcessId("target-process")
            .build();
    final Record<CaseRecordValue> record =
        factory.generateRecord(
            ValueType.CASE, r -> r.withIntent(CaseIntent.MIGRATED).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter).updateProcessDefinitionId(value.getCaseKey(), "target-process");
    verifyNoMoreInteractions(caseWriter);
  }
}
