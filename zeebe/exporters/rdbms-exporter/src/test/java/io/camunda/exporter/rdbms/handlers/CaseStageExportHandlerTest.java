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

import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.db.rdbms.write.service.CaseWriter;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseStageRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class CaseStageExportHandlerTest {

  private final ProtocolFactory factory = new ProtocolFactory();
  private final CaseWriter caseWriter = mock(CaseWriter.class);
  private final CaseStageExportHandler handler = new CaseStageExportHandler(caseWriter);

  @ParameterizedTest
  @EnumSource(
      value = CaseStageIntent.class,
      names = {"CREATED", "ACTIVATED", "COMPLETED", "TERMINATED", "MIGRATED", "DELETED"})
  void shouldExportIntent(final CaseStageIntent intent) {
    // given
    final Record<CaseStageRecordValue> record =
        factory.generateRecord(ValueType.CASE_STAGE, r -> r.withIntent(intent));

    // when - then
    assertThat(handler.canExport(record)).isTrue();
  }

  @Test
  void shouldNotExportOtherValueType() {
    // given
    final Record<CaseStageRecordValue> record =
        factory.generateRecord(ValueType.CASE, r -> r.withIntent(CaseIntent.CREATED));

    // when - then
    assertThat(handler.canExport(record)).isFalse();
  }

  @Test
  void shouldCreateStageOnCreated() {
    // given
    final var value =
        ImmutableCaseStageRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseStageRecordValue.class))
            .withState(io.camunda.zeebe.protocol.record.value.CaseStageState.NOT_STARTED)
            .withStart(true)
            .withAlternative(false)
            .withNextStageIds(List.of("stage-2", "stage-3"))
            .build();
    final Record<CaseStageRecordValue> record =
        factory.generateRecord(
            ValueType.CASE_STAGE, r -> r.withIntent(CaseStageIntent.CREATED).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter)
        .createStage(
            new CaseStageDbModel(
                value.getCaseKey(),
                value.getElementId(),
                value.getName(),
                true,
                false,
                CaseStageState.NOT_STARTED,
                List.of("stage-2", "stage-3")));
    verifyNoMoreInteractions(caseWriter);
  }

  @ParameterizedTest
  @CsvSource({"ACTIVATED, ACTIVE", "COMPLETED, COMPLETED", "TERMINATED, TERMINATED"})
  void shouldUpdateStageStateOnOtherIntents(
      final CaseStageIntent intent,
      final io.camunda.zeebe.protocol.record.value.CaseStageState stageState) {
    // given
    final var value =
        ImmutableCaseStageRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseStageRecordValue.class))
            .withState(stageState)
            .build();
    final Record<CaseStageRecordValue> record =
        factory.generateRecord(ValueType.CASE_STAGE, r -> r.withIntent(intent).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter)
        .updateStageState(
            value.getCaseKey(), value.getElementId(), CaseStageState.valueOf(stageState.name()));
    verifyNoMoreInteractions(caseWriter);
  }

  @Test
  void shouldMigrateStageOnMigrated() {
    // given
    final var value =
        ImmutableCaseStageRecordValue.builder()
            .from(factory.generateObject(ImmutableCaseStageRecordValue.class))
            .withState(io.camunda.zeebe.protocol.record.value.CaseStageState.ACTIVE)
            .withName("Migrated stage")
            .withStart(true)
            .withAlternative(true)
            .withNextStageIds(List.of("stage-2"))
            .build();
    final Record<CaseStageRecordValue> record =
        factory.generateRecord(
            ValueType.CASE_STAGE, r -> r.withIntent(CaseStageIntent.MIGRATED).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter)
        .migrateStage(
            new CaseStageDbModel(
                value.getCaseKey(),
                value.getElementId(),
                "Migrated stage",
                true,
                true,
                CaseStageState.ACTIVE,
                List.of("stage-2")));
    verifyNoMoreInteractions(caseWriter);
  }

  @Test
  void shouldDeleteStageOnDeleted() {
    // given
    final var value = factory.generateObject(ImmutableCaseStageRecordValue.class);
    final Record<CaseStageRecordValue> record =
        factory.generateRecord(
            ValueType.CASE_STAGE, r -> r.withIntent(CaseStageIntent.DELETED).withValue(value));

    // when
    handler.export(record);

    // then
    verify(caseWriter).deleteStage(value.getCaseKey(), value.getElementId());
    verifyNoMoreInteractions(caseWriter);
  }
}
