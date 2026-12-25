/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseStageRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class CaseStageDeletedHandlerTest {

  private static final String INDEX_NAME = CaseTemplate.INDEX_NAME;
  private static final int PARTITION_ID = 3;

  private final ProtocolFactory factory = new ProtocolFactory();
  private final CaseStageDeletedHandler underTest = new CaseStageDeletedHandler(INDEX_NAME);

  @Test
  void shouldReturnCorrectHandlerMetadata() {
    // when - then
    assertThat(underTest.getHandledValueType()).isEqualTo(ValueType.CASE_STAGE);
    assertThat(underTest.getEntityType()).isEqualTo(CaseStageEntity.class);
    assertThat(underTest.getIndexName()).isEqualTo(INDEX_NAME);
  }

  @Test
  void shouldHandleDeletedStage() {
    // given
    final var record = record(CaseStageIntent.DELETED, stageValue().build());

    // when - then
    assertThat(underTest.handlesRecord(record)).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseStageIntent.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"DELETED"})
  void shouldNotHandleOtherCaseStageIntents(final CaseStageIntent intent) {
    // given
    final var record = record(intent, stageValue().build());

    // when - then
    assertThat(underTest.handlesRecord(record)).isFalse();
  }

  @Test
  void shouldUseTheCaseKeyAndTheElementIdAsTheId() {
    // given
    final var value = stageValue().withCaseKey(1234L).withElementId("review").build();

    // when - then
    assertThat(underTest.generateIds(record(CaseStageIntent.DELETED, value)))
        .containsExactly("1234-review");
  }

  @Test
  void shouldDeleteTheDocumentRoutedByTheCaseKeyOnFlush() {
    // given
    final var value = stageValue().withCaseKey(1234L).withElementId("review").build();
    final var record = record(CaseStageIntent.DELETED, value);
    final var entity = underTest.createNewEntity(underTest.generateIds(record).getFirst());
    underTest.updateEntity(record, entity);
    final var index = TargetIndex.mainIndex(INDEX_NAME);
    final var batchRequest = mock(BatchRequest.class);

    // when
    underTest.flush(index, entity, batchRequest);

    // then the routing finds the stage on the shard of its case, where the join put it
    verify(batchRequest).deleteWithRouting(index, "1234-review", "1234");
    verifyNoMoreInteractions(batchRequest);
  }

  private ImmutableCaseStageRecordValue.Builder stageValue() {
    return ImmutableCaseStageRecordValue.builder()
        .from(factory.generateObject(CaseStageRecordValue.class))
        .withStorageOrdinal(0);
  }

  private Record<CaseStageRecordValue> record(
      final CaseStageIntent intent, final CaseStageRecordValue value) {
    return ImmutableRecord.<CaseStageRecordValue>builder()
        .withValueType(ValueType.CASE_STAGE)
        .withIntent(intent)
        .withPartitionId(PARTITION_ID)
        .withPosition(100L)
        .withKey(value.getCaseKey())
        .withTimestamp(1_700_000_000_123L)
        .withValue(value)
        .build();
  }
}
