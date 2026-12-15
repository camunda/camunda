/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.exporter.handlers.ExportHandler.IdAndIndex;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.entities.post.PostImporterActionType;
import io.camunda.webapps.schema.entities.post.PostImporterQueueEntity;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.value.ImmutableIncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

public class PostImporterQueueFromIncidentHandlerTest {

  private final ProtocolFactory factory = new ProtocolFactory();
  private final String indexName = "test-post-import-queue";
  private final PostImporterQueueFromIncidentHandler underTest =
      new PostImporterQueueFromIncidentHandler(indexName);

  @Test
  void testGetHandledValueType() {
    assertThat(underTest.getHandledValueType()).isEqualTo(ValueType.INCIDENT);
  }

  @Test
  void testGetEntityType() {
    assertThat(underTest.getEntityType()).isEqualTo(PostImporterQueueEntity.class);
  }

  @ParameterizedTest
  @EnumSource(
      value = IncidentIntent.class,
      names = {"CREATED", "MIGRATED", "RESOLVED"})
  void shouldHandleRecordWithSupportedIntent(final IncidentIntent intent) {
    // given
    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(ValueType.INCIDENT, r -> r.withIntent(intent));

    // when - then
    assertThat(underTest.handlesRecord(incidentRecord)).isTrue();
  }

  @Test
  void shouldNotHandleResolveIntentRecords() {
    // given
    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(ValueType.INCIDENT, r -> r.withIntent(IncidentIntent.RESOLVE));

    // when - then
    assertThat(underTest.handlesRecord(incidentRecord)).isFalse();
  }

  @Test
  void shouldExtractIdAndIndexesForCreated() {
    // given
    final TargetIndexLocator indexLocator = mock(TargetIndexLocator.class);
    final TargetIndex index = TargetIndex.mainIndex(indexName);
    when(indexLocator.locateOrdinalIndex(eq(indexName), any())).thenReturn(index);

    final long expectedId = 123;
    final IncidentRecordValue decisionRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .build();

    final Record<IncidentRecordValue> decisionRecord =
        factory.generateRecord(
            ValueType.INCIDENT,
            r ->
                r.withIntent(IncidentIntent.CREATED)
                    .withValue(decisionRecordValue)
                    .withKey(expectedId));

    // when - then
    assertThat(underTest.extractIdAndIndexes(indexLocator, decisionRecord))
        .containsExactly(new IdAndIndex(expectedId + "-" + IncidentIntent.CREATED, index));
  }

  @Test
  void shouldExtractIdAndIndexesForMigrated() {
    // given
    final TargetIndexLocator indexLocator = mock(TargetIndexLocator.class);
    final TargetIndex index = TargetIndex.mainIndex(indexName);
    when(indexLocator.locateOrdinalIndex(eq(indexName), any())).thenReturn(index);

    final long expectedId = 123;
    final IncidentRecordValue decisionRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .build();

    final Record<IncidentRecordValue> decisionRecord =
        factory.generateRecord(
            ValueType.INCIDENT,
            r ->
                r.withIntent(IncidentIntent.MIGRATED)
                    .withValue(decisionRecordValue)
                    .withKey(expectedId));

    // when - then
    assertThat(underTest.extractIdAndIndexes(indexLocator, decisionRecord))
        .containsExactly(new IdAndIndex(expectedId + "-" + IncidentIntent.CREATED, index));
  }

  @Test
  void shouldCreateNewEntity() {
    // when
    final var result = underTest.createNewEntity("id");

    // then
    assertThat(result).isNotNull();
    assertThat(result.getId()).isEqualTo("id");
  }

  @Test
  void shouldAddEntityWithPartitionRoutingOnFlush() {
    // given
    final int partitionId = 3;
    final PostImporterQueueEntity inputEntity =
        new PostImporterQueueEntity().setId("111").setPartitionId(partitionId);
    final TargetIndex index = TargetIndex.mainIndex("test-index");
    final BatchRequest mockRequest = mock(BatchRequest.class);

    // when
    underTest.flush(index, inputEntity, mockRequest);

    // then
    verify(mockRequest, times(1)).addWithRouting(index, inputEntity, String.valueOf(partitionId));
  }

  @Test
  void shouldUpdateEntityFromRecord() {
    // given
    final long recordKey = 123L;
    final IncidentRecordValue incidentRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .build();

    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(
            ValueType.INCIDENT,
            r ->
                r.withIntent(IncidentIntent.CREATED)
                    .withValue(incidentRecordValue)
                    .withKey(recordKey));

    // when
    final PostImporterQueueEntity postImporterQueueEntity = new PostImporterQueueEntity();
    underTest.updateEntity(incidentRecord, postImporterQueueEntity);

    // then
    assertThat(postImporterQueueEntity.getId()).isEqualTo(recordKey + "-" + IncidentIntent.CREATED);
    assertThat(postImporterQueueEntity.getKey()).isEqualTo(123L);
    assertThat(postImporterQueueEntity.getIntent()).isEqualTo(IncidentIntent.CREATED.name());
    assertThat(postImporterQueueEntity.getActionType()).isEqualTo(PostImporterActionType.INCIDENT);
    assertThat(postImporterQueueEntity.getCreationTime()).isNotNull();
    assertThat(postImporterQueueEntity.getPartitionId()).isEqualTo(incidentRecord.getPartitionId());
    assertThat(postImporterQueueEntity.getPosition()).isEqualTo(incidentRecord.getPosition());
    assertThat(postImporterQueueEntity.getProcessInstanceKey())
        .isEqualTo(incidentRecordValue.getProcessInstanceKey());
    assertThat(postImporterQueueEntity.getRootProcessInstanceKey())
        .isPositive()
        .isEqualTo(incidentRecordValue.getRootProcessInstanceKey());
  }

  @Test
  void shouldNotSetRootProcessInstanceKeyWhenDefault() {
    // given
    final IncidentRecordValue incidentRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .withRootProcessInstanceKey(-1L)
            .build();

    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(
            ValueType.INCIDENT,
            r -> r.withIntent(IncidentIntent.CREATED).withValue(incidentRecordValue));

    // when
    final PostImporterQueueEntity postImporterQueueEntity = new PostImporterQueueEntity();
    underTest.updateEntity(incidentRecord, postImporterQueueEntity);

    // then
    assertThat(postImporterQueueEntity.getRootProcessInstanceKey()).isNull();
  }

  @Test
  void shouldSetStorageOrdinalFromRecord() {
    // given
    final IncidentRecordValue incidentRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .withStorageOrdinal(1001)
            .build();

    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(
            ValueType.INCIDENT,
            r -> r.withIntent(IncidentIntent.CREATED).withValue(incidentRecordValue));

    // when
    final PostImporterQueueEntity postImporterQueueEntity = new PostImporterQueueEntity();
    underTest.updateEntity(incidentRecord, postImporterQueueEntity);

    // then
    assertThat(postImporterQueueEntity.getStorageOrdinal()).isEqualTo(1001);
  }

  @Test
  void shouldNotSetStorageOrdinalFromRecordWhenDefault() {
    // given
    final IncidentRecordValue incidentRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .withStorageOrdinal(StorageOrdinalRelated.MAIN_INDEX)
            .build();

    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(
            ValueType.INCIDENT,
            r -> r.withIntent(IncidentIntent.CREATED).withValue(incidentRecordValue));

    // when
    final PostImporterQueueEntity postImporterQueueEntity = new PostImporterQueueEntity();
    underTest.updateEntity(incidentRecord, postImporterQueueEntity);

    // then
    assertThat(postImporterQueueEntity.getStorageOrdinal()).isNull();
  }

  @Test
  void shouldUpdateMigratedIntentAsCreatedFromRecord() {
    // given
    final long recordKey = 123L;
    final IncidentRecordValue incidentRecordValue =
        ImmutableIncidentRecordValue.builder()
            .from(factory.generateObject(IncidentRecordValue.class))
            .build();

    final Record<IncidentRecordValue> incidentRecord =
        factory.generateRecord(
            ValueType.DECISION,
            r ->
                r.withIntent(IncidentIntent.MIGRATED)
                    .withValue(incidentRecordValue)
                    .withKey(recordKey));

    // when
    final PostImporterQueueEntity postImporterQueueEntity = new PostImporterQueueEntity();
    underTest.updateEntity(incidentRecord, postImporterQueueEntity);

    // then
    assertThat(postImporterQueueEntity.getId()).isEqualTo(recordKey + "-" + IncidentIntent.CREATED);
    assertThat(postImporterQueueEntity.getKey()).isEqualTo(incidentRecord.getKey());
    assertThat(postImporterQueueEntity.getIntent()).isEqualTo(IncidentIntent.CREATED.name());
  }
}
