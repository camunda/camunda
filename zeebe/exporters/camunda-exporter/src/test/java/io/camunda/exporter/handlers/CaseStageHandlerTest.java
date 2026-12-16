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

import io.camunda.exporter.handlers.ExportHandler.IdAndIndex;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.webapps.schema.entities.cases.CaseStageState;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseStageRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class CaseStageHandlerTest {

  private static final String INDEX_NAME = CaseTemplate.INDEX_NAME;
  private static final int PARTITION_ID = 3;

  private final ProtocolFactory factory = new ProtocolFactory();
  private final CaseStageHandler underTest = new CaseStageHandler(INDEX_NAME);

  @Test
  void shouldReturnCorrectHandlerMetadata() {
    // when - then
    assertThat(underTest.getHandledValueType()).isEqualTo(ValueType.CASE_STAGE);
    assertThat(underTest.getEntityType()).isEqualTo(CaseStageEntity.class);
    assertThat(underTest.getIndexName()).isEqualTo(INDEX_NAME);
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseStageIntent.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"MIGRATED", "DELETED"})
  void shouldHandleSupportedCaseStageIntents(final CaseStageIntent intent) {
    // given
    final var record = record(intent, stageValue().build());

    // when - then
    assertThat(underTest.handlesRecord(record)).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseStageIntent.class,
      mode = EnumSource.Mode.INCLUDE,
      names = {"MIGRATED", "DELETED"})
  void shouldNotHandleUnsupportedCaseStageIntents(final CaseStageIntent intent) {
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
    assertThat(underTest.generateIds(record(CaseStageIntent.CREATED, value)))
        .containsExactly("1234-review");
  }

  @Test
  void shouldRouteToTheOrdinalIndexOfTheRecord() {
    // given
    final var value =
        stageValue().withCaseKey(1234L).withElementId("review").withStorageOrdinal(5).build();

    // when
    final var result =
        underTest.extractIdAndIndexes(
            new TargetIndexLocator(), record(CaseStageIntent.CREATED, value));

    // then
    assertThat(result)
        .containsExactly(new IdAndIndex("1234-review", TargetIndex.ordinalIndex(INDEX_NAME, 5)));
  }

  @Test
  void shouldRouteToTheMainIndexWithoutAnOrdinal() {
    // given
    final var value =
        stageValue().withCaseKey(1234L).withElementId("review").withStorageOrdinal(0).build();

    // when
    final var result =
        underTest.extractIdAndIndexes(
            new TargetIndexLocator(), record(CaseStageIntent.CREATED, value));

    // then
    assertThat(result)
        .containsExactly(new IdAndIndex("1234-review", TargetIndex.mainIndex(INDEX_NAME)));
  }

  @Test
  void shouldMapTheRecordToTheEntity() {
    // given
    final var value =
        stageValue()
            .withCaseKey(1234L)
            .withElementId("review")
            .withName("Review")
            .withState(io.camunda.zeebe.protocol.record.value.CaseStageState.ACTIVE)
            .withStart(false)
            .withAlternative(true)
            .withNextStageIds(List.of("approve", "reject"))
            .withProcessInstanceKey(5678L)
            .withBpmnProcessId("claimProcess")
            .withTenantId("tenant-a")
            .build();

    // when
    final var entity = entityOf(record(CaseStageIntent.ACTIVATED, value));

    // then
    assertThat(entity.getId()).isEqualTo("id");
    assertThat(entity.getCaseKey()).isEqualTo(1234L);
    assertThat(entity.getElementId()).isEqualTo("review");
    assertThat(entity.getName()).isEqualTo("Review");
    assertThat(entity.getState()).isEqualTo(CaseStageState.ACTIVE);
    assertThat(entity.isStart()).isFalse();
    assertThat(entity.isAlternative()).isTrue();
    assertThat(entity.getNextStageIds()).containsExactly("approve", "reject");
    assertThat(entity.getProcessInstanceKey()).isEqualTo(5678L);
    assertThat(entity.getRootProcessInstanceKey())
        .as("the process instance key of the record is already the root process instance")
        .isEqualTo(5678L);
    assertThat(entity.getProcessDefinitionId()).isEqualTo("claimProcess");
    assertThat(entity.getTenantId()).isEqualTo("tenant-a");
    assertThat(entity.getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(entity.getJoin())
        .isEqualTo(new CaseJoinRelation(CaseTemplate.STAGE_JOIN_RELATION, 1234L));
  }

  @Test
  void shouldStoreAStageWithoutANameAndNextStagesAsEmpty() {
    // given
    final var value = stageValue().withName("").withNextStageIds(List.of()).build();

    // when
    final var entity = entityOf(record(CaseStageIntent.CREATED, value));

    // then
    assertThat(entity.getName()).isEmpty();
    assertThat(entity.getNextStageIds()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(io.camunda.zeebe.protocol.record.value.CaseStageState.class)
  void shouldMapEveryStageState(final io.camunda.zeebe.protocol.record.value.CaseStageState state) {
    // given
    final var value = stageValue().withState(state).build();

    // when
    final var entity = entityOf(record(CaseStageIntent.CREATED, value));

    // then
    assertThat(entity.getState()).isEqualTo(CaseStageState.valueOf(state.name()));
  }

  @Test
  void shouldOverwriteTheWholeDocumentRoutedByTheCaseKeyOnFlush() {
    // given
    final var entity =
        entityOf(record(CaseStageIntent.CREATED, stageValue().withCaseKey(1234L).build()));
    final var index = TargetIndex.mainIndex(INDEX_NAME);
    final var batchRequest = mock(BatchRequest.class);

    // when
    underTest.flush(index, entity, batchRequest);

    // then every record carries the full stage, so there is no upsert and nothing to merge. The
    // routing puts the stage on the shard of its case, which the join requires
    verify(batchRequest).addWithRouting(index, entity, "1234");
    verifyNoMoreInteractions(batchRequest);
  }

  private CaseStageEntity entityOf(final Record<CaseStageRecordValue> record) {
    final var entity = underTest.createNewEntity("id");
    underTest.updateEntity(record, entity);
    return entity;
  }

  /** A stage with the random fields of the factory, and a main index storage ordinal. */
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
