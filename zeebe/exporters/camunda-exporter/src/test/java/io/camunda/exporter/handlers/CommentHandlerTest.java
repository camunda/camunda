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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.exporter.handlers.ExportHandler.IdAndIndex;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.entities.comment.CommentEntity;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommentIntent;
import io.camunda.zeebe.protocol.record.value.CommentRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCommentRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

final class CommentHandlerTest {

  private final ProtocolFactory factory = new ProtocolFactory();
  private final String indexName = "comment";
  private final CommentHandler underTest = new CommentHandler(indexName);

  @Test
  void shouldHandleCommentValueType() {
    assertThat(underTest.getHandledValueType()).isEqualTo(ValueType.COMMENT);
    assertThat(underTest.getEntityType()).isEqualTo(CommentEntity.class);
  }

  @Test
  void shouldOnlyHandleCreatedEvents() {
    assertThat(underTest.handlesRecord(record(CommentIntent.CREATED, commentValue()))).isTrue();
    assertThat(underTest.handlesRecord(record(CommentIntent.CREATE, commentValue()))).isFalse();
  }

  @Test
  void shouldExtractIdAndOrdinalIndex() {
    // given
    final TargetIndexLocator indexLocator = mock(TargetIndexLocator.class);
    final TargetIndex index = TargetIndex.mainIndex(indexName);
    when(indexLocator.locateOrdinalIndex(eq(indexName), any())).thenReturn(index);
    final var record = record(CommentIntent.CREATED, commentValue());

    // when - then
    assertThat(underTest.extractIdAndIndexes(indexLocator, record))
        .containsExactly(new IdAndIndex(String.valueOf(record.getKey()), index));
  }

  @Test
  void shouldUpdateEntityFromRecord() {
    // given
    final var value = commentValue();
    final var record = record(CommentIntent.CREATED, value);
    final var entity = underTest.createNewEntity(String.valueOf(record.getKey()));

    // when
    underTest.updateEntity(record, entity);

    // then
    assertThat(entity.getId()).isEqualTo(String.valueOf(record.getKey()));
    assertThat(entity.getKey()).isEqualTo(record.getKey());
    assertThat(entity.getPartitionId()).isEqualTo(record.getPartitionId());
    assertThat(entity.getProcessInstanceKey()).isEqualTo(value.getProcessInstanceKey());
    assertThat(entity.getRootProcessInstanceKey()).isEqualTo(value.getRootProcessInstanceKey());
    assertThat(entity.getProcessDefinitionKey()).isEqualTo(value.getProcessDefinitionKey());
    assertThat(entity.getBpmnProcessId()).isEqualTo(value.getBpmnProcessId());
    assertThat(entity.getTenantId()).isEqualTo(value.getTenantId());
    assertThat(entity.getContent()).isEqualTo("Customer called back");
    assertThat(entity.getCreatorId()).isEqualTo("demo");
    assertThat(entity.getCreatorType()).isEqualTo("USER");
    assertThat(entity.getCreationDate())
        .isEqualTo(
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(record.getTimestamp()), ZoneOffset.UTC));
  }

  @Test
  void shouldStoreUnknownCreatorAsNull() {
    // given
    final var value =
        ImmutableCommentRecordValue.builder()
            .from(commentValue())
            .withCreatorId("")
            .withCreatorType("")
            .build();
    final var record = record(CommentIntent.CREATED, value);
    final var entity = underTest.createNewEntity("id");

    // when
    underTest.updateEntity(record, entity);

    // then
    assertThat(entity.getCreatorId()).isNull();
    assertThat(entity.getCreatorType()).isNull();
  }

  @Test
  void shouldAddEntityOnFlush() {
    // given
    final var entity = new CommentEntity().setId("id");
    final var index = TargetIndex.mainIndex(indexName);
    final var batchRequest = mock(BatchRequest.class);

    // when
    underTest.flush(index, entity, batchRequest);

    // then
    verify(batchRequest).add(index, entity);
  }

  private CommentRecordValue commentValue() {
    return ImmutableCommentRecordValue.builder()
        .from(factory.generateObject(CommentRecordValue.class))
        .withContent("Customer called back")
        .withCreatorId("demo")
        .withCreatorType("USER")
        .build();
  }

  private Record<CommentRecordValue> record(
      final CommentIntent intent, final CommentRecordValue value) {
    return factory.generateRecord(ValueType.COMMENT, r -> r.withIntent(intent).withValue(value));
  }
}
