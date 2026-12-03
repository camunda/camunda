/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.ExportHandler.IdAndIndex;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.index.TargetIndexLocator;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.entities.StorageOrdinalEntity;
import io.camunda.webapps.schema.entities.StorageOrdinalState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StorageOrdinalHandlerTest {

  private static final String INDEX_NAME = "test-storage-ordinal";

  private final ProtocolFactory factory = new ProtocolFactory();
  private final StorageOrdinalHandler underTest = new StorageOrdinalHandler(INDEX_NAME);

  @Test
  void shouldHandleProcessInstanceRecords() {
    assertThat(underTest.getHandledValueType()).isEqualTo(ValueType.PROCESS_INSTANCE);
    assertThat(underTest.getEntityType()).isEqualTo(StorageOrdinalEntity.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 1000, 1001})
  void shouldHandleRecordWithStorageOrdinal(final int storageOrdinal) {
    // given
    final var record = recordWithOrdinal(storageOrdinal, 1L);

    // when - then
    assertThat(underTest.handlesRecord(record)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void shouldNotHandleRecordOutsideAnOrdinal(final int storageOrdinal) {
    // given
    final var record = recordWithOrdinal(storageOrdinal, 1L);

    // when - then
    assertThat(underTest.handlesRecord(record)).isFalse();
  }

  @Test
  void shouldUseStorageOrdinalAsId() {
    // given
    final var record = recordWithOrdinal(1001, 1L);

    // when
    final var ids = underTest.generateIds(record);

    // then
    assertThat(ids).containsExactly("1001");
  }

  @Test
  void shouldWriteToMainIndex() {
    // given
    final var record = recordWithOrdinal(1001, 1L);
    final var indexLocator = mock(TargetIndexLocator.class);
    final var index = TargetIndex.mainIndex(INDEX_NAME);
    when(indexLocator.locateMainIndex(eq(INDEX_NAME))).thenReturn(index);

    // when
    final var idAndIndexes = underTest.extractIdAndIndexes(indexLocator, record);

    // then
    assertThat(idAndIndexes).containsExactly(new IdAndIndex("1001", index));
  }

  @Test
  void shouldCreateActiveOrdinalFromRecord() {
    // given
    final var timestamp = 1_700_000_000_000L;
    final var record = recordWithOrdinal(1001, timestamp);
    final var entity = underTest.createNewEntity("1001");

    // when
    underTest.updateEntity(record, entity);

    // then
    assertThat(entity.getId()).isEqualTo("1001");
    assertThat(entity.getStorageOrdinal()).isEqualTo(1001);
    assertThat(entity.getState()).isEqualTo(StorageOrdinalState.ACTIVE);
    assertThat(entity.getCreatedAt())
        .isEqualTo(Instant.ofEpochMilli(timestamp).atOffset(ZoneOffset.UTC));
  }

  @Test
  void shouldKeepCreatedAtOfFirstRecordInBatch() {
    // given
    final var entity = underTest.createNewEntity("1001");
    underTest.updateEntity(recordWithOrdinal(1001, 1_000L), entity);

    // when
    underTest.updateEntity(recordWithOrdinal(1001, 2_000L), entity);

    // then
    assertThat(entity.getCreatedAt())
        .isEqualTo(Instant.ofEpochMilli(1_000L).atOffset(ZoneOffset.UTC));
  }

  @Test
  void shouldNotHandleOrdinalAgainOnceSeen() {
    // given
    final var record = recordWithOrdinal(1001, 1L);
    underTest.updateEntity(record, underTest.createNewEntity("1001"));

    // when - then
    assertThat(underTest.handlesRecord(recordWithOrdinal(1001, 2L))).isFalse();
    assertThat(underTest.handlesRecord(recordWithOrdinal(1002, 2L))).isTrue();
  }

  @Test
  void shouldHandleOrdinalAgainOnceEvictedFromBoundedCache() {
    // given - far more ordinals than the cache keeps
    final var ordinals = IntStream.rangeClosed(1001, 1300).toArray();
    for (final int ordinal : ordinals) {
      underTest.updateEntity(
          recordWithOrdinal(ordinal, 1L), underTest.createNewEntity(String.valueOf(ordinal)));
    }

    // when
    final var handledAgain =
        IntStream.of(ordinals)
            .filter(ordinal -> underTest.handlesRecord(recordWithOrdinal(ordinal, 2L)))
            .count();

    // then - which ordinals are evicted is up to the cache, but most of them must be
    assertThat(handledAgain).isGreaterThanOrEqualTo(ordinals.length - 100L);
  }

  @Test
  void shouldFlushAsUpsertThatLeavesExistingDocumentUnchanged() throws PersistenceException {
    // given
    final var index = TargetIndex.mainIndex(INDEX_NAME);
    final var batchRequest = mock(BatchRequest.class);
    final var entity =
        new StorageOrdinalEntity()
            .setId("1001")
            .setStorageOrdinal(1001)
            .setState(StorageOrdinalState.ACTIVE);

    // when
    underTest.flush(index, entity, batchRequest);

    // then
    verify(batchRequest).upsert(index, "1001", entity, Map.of());
    verifyNoMoreInteractions(batchRequest);
  }

  private Record<ProcessInstanceRecordValue> recordWithOrdinal(
      final int storageOrdinal, final long timestamp) {
    final var value =
        ImmutableProcessInstanceRecordValue.builder().withStorageOrdinal(storageOrdinal).build();
    return factory.generateRecord(
        ValueType.PROCESS_INSTANCE, b -> b.withValue(value).withTimestamp(timestamp));
  }
}
