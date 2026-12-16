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
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import io.camunda.webapps.schema.entities.cases.CaseState;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class CaseHandlerTest {

  private static final String INDEX_NAME = CaseTemplate.INDEX_NAME;
  private static final int PARTITION_ID = 3;

  private final ProtocolFactory factory = new ProtocolFactory();
  private final CaseHandler underTest = new CaseHandler(INDEX_NAME);

  @Test
  void shouldReturnCorrectHandlerMetadata() {
    // when - then
    assertThat(underTest.getHandledValueType()).isEqualTo(ValueType.CASE);
    assertThat(underTest.getEntityType()).isEqualTo(CaseEntity.class);
    assertThat(underTest.getIndexName()).isEqualTo(INDEX_NAME);
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseIntent.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"MIGRATED"})
  void shouldHandleSupportedCaseIntents(final CaseIntent intent) {
    // given
    final var record = record(intent, caseValue().build());

    // when - then
    assertThat(underTest.handlesRecord(record)).isTrue();
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseIntent.class,
      mode = EnumSource.Mode.INCLUDE,
      names = {"MIGRATED"})
  void shouldNotHandleUnsupportedCaseIntents(final CaseIntent intent) {
    // given
    final var record = record(intent, caseValue().build());

    // when - then
    assertThat(underTest.handlesRecord(record)).isFalse();
  }

  @Test
  void shouldUseTheCaseKeyAsTheId() {
    // given
    final var record = record(CaseIntent.CREATED, caseValue().withCaseKey(1234L).build());

    // when - then
    assertThat(underTest.generateIds(record)).containsExactly("1234");
  }

  @Test
  void shouldRouteToTheOrdinalIndexOfTheRecord() {
    // given
    final var record =
        record(CaseIntent.CREATED, caseValue().withCaseKey(1234L).withStorageOrdinal(5).build());

    // when
    final var result = underTest.extractIdAndIndexes(new TargetIndexLocator(), record);

    // then
    assertThat(result)
        .containsExactly(new IdAndIndex("1234", TargetIndex.ordinalIndex(INDEX_NAME, 5)));
  }

  @Test
  void shouldRouteToTheMainIndexWithoutAnOrdinal() {
    // given
    final var record =
        record(CaseIntent.CREATED, caseValue().withCaseKey(1234L).withStorageOrdinal(0).build());

    // when
    final var result = underTest.extractIdAndIndexes(new TargetIndexLocator(), record);

    // then
    assertThat(result).containsExactly(new IdAndIndex("1234", TargetIndex.mainIndex(INDEX_NAME)));
  }

  @Test
  void shouldMapTheRecordToTheEntity() {
    // given
    final var value =
        caseValue()
            .withCaseKey(1234L)
            .withState(CaseLifecycleState.SUSPENDED)
            .withProcessInstanceKey(5678L)
            .withBpmnProcessId("claimProcess")
            .withBusinessId("claim-42")
            .withTitle("Claim of Jane")
            .withTenantId("tenant-a")
            .build();

    // when
    final var entity = entityOf(record(CaseIntent.CREATED, value));

    // then
    assertThat(entity.getId()).isEqualTo("id");
    assertThat(entity.getCaseKey()).isEqualTo(1234L);
    assertThat(entity.getProcessInstanceKey()).isEqualTo(5678L);
    assertThat(entity.getProcessDefinitionId()).isEqualTo("claimProcess");
    assertThat(entity.getTenantId()).isEqualTo("tenant-a");
    assertThat(entity.getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(entity.getBusinessId()).isEqualTo("claim-42");
    assertThat(entity.getTitle()).isEqualTo("Claim of Jane");
    assertThat(entity.getState()).isEqualTo(CaseState.SUSPENDED);
    assertThat(entity.getJoin()).isEqualTo(new CaseJoinRelation(CaseTemplate.CASE_JOIN_RELATION));
  }

  @Test
  void shouldUseTheProcessInstanceKeyAsTheRootProcessInstanceKey() {
    // given
    final var value = caseValue().withProcessInstanceKey(5678L).build();

    // when
    final var entity = entityOf(record(CaseIntent.CREATED, value));

    // then
    assertThat(entity.getRootProcessInstanceKey()).isEqualTo(5678L);
  }

  @Test
  void shouldStoreAnEmptyBusinessIdAndTitleAsAbsent() {
    // given
    final var value = caseValue().withBusinessId("").withTitle("").build();

    // when
    final var entity = entityOf(record(CaseIntent.CREATED, value));

    // then
    assertThat(entity.getBusinessId()).isNull();
    assertThat(entity.getTitle()).isNull();
  }

  @ParameterizedTest
  @EnumSource(CaseLifecycleState.class)
  void shouldMapEveryLifecycleState(final CaseLifecycleState state) {
    // given
    final var value = caseValue().withState(state).build();

    // when
    final var entity = entityOf(record(CaseIntent.CREATED, value));

    // then
    assertThat(entity.getState()).isEqualTo(CaseState.valueOf(state.name()));
  }

  @Test
  void shouldOverwriteTheWholeDocumentOnFlush() {
    // given
    final var entity = entityOf(record(CaseIntent.CREATED, caseValue().build()));
    final var index = TargetIndex.mainIndex(INDEX_NAME);
    final var batchRequest = mock(BatchRequest.class);

    // when
    underTest.flush(index, entity, batchRequest);

    // then every event carries the full case, so there is no upsert and nothing to merge. The
    // document id is the case key, so the stages routed by case key land on the same shard
    verify(batchRequest).add(index, entity);
    verifyNoMoreInteractions(batchRequest);
  }

  private CaseEntity entityOf(final Record<CaseRecordValue> record) {
    final var entity = underTest.createNewEntity("id");
    underTest.updateEntity(record, entity);
    return entity;
  }

  /** A case with the random fields of the factory, and a main index storage ordinal. */
  private ImmutableCaseRecordValue.Builder caseValue() {
    return ImmutableCaseRecordValue.builder()
        .from(factory.generateObject(CaseRecordValue.class))
        .withStorageOrdinal(0);
  }

  private Record<CaseRecordValue> record(final CaseIntent intent, final CaseRecordValue value) {
    return ImmutableRecord.<CaseRecordValue>builder()
        .withValueType(ValueType.CASE)
        .withIntent(intent)
        .withPartitionId(PARTITION_ID)
        .withPosition(100L)
        .withKey(value.getCaseKey())
        .withTimestamp(1_700_000_000_123L)
        .withValue(value)
        .build();
  }
}
