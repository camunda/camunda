/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms.handlers.batchoperation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.db.rdbms.write.domain.BatchOperationDbModel;
import io.camunda.db.rdbms.write.service.BatchOperationWriter;
import io.camunda.db.rdbms.write.service.HistoryCleanupService;
import io.camunda.zeebe.exporter.common.cache.ExporterEntityCache;
import io.camunda.zeebe.exporter.common.cache.batchoperation.CachedBatchOperationEntity;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.value.BatchOperationCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.ImmutableBatchOperationCreationRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import io.camunda.zeebe.util.DateUtil;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class BatchOperationCreatedExportHandlerTest {

  private static final OffsetDateTime LATE_CLEANUP_DATE =
      OffsetDateTime.parse("2026-12-23T10:00:00Z");

  private final ProtocolFactory factory = new ProtocolFactory();

  @SuppressWarnings("unchecked")
  private final ExporterEntityCache<String, CachedBatchOperationEntity> batchOperationCache =
      mock(ExporterEntityCache.class);

  private final BatchOperationWriter batchOperationWriter = mock(BatchOperationWriter.class);
  private final HistoryCleanupService historyCleanupService = mock(HistoryCleanupService.class);

  private final BatchOperationCreatedExportHandler handler =
      new BatchOperationCreatedExportHandler(
          batchOperationWriter, historyCleanupService, batchOperationCache);

  @BeforeEach
  void setUp() {
    when(historyCleanupService.cleanupDateForLateBatchOperation(any(), any()))
        .thenReturn(LATE_CLEANUP_DATE);
  }

  @Test
  void shouldUseCleanupDateForLateBatchOperationOnNonLeadPartition() {
    // given
    final var record = createRecord(2, 1);

    // when
    handler.export(record);

    // then
    assertThat(createdBatchOperation().historyCleanupDate()).isEqualTo(LATE_CLEANUP_DATE);
    verify(historyCleanupService)
        .cleanupDateForLateBatchOperation(
            eq(io.camunda.search.entities.BatchOperationType.RESOLVE_INCIDENT),
            eq(DateUtil.toOffsetDateTime(record.getTimestamp())));
  }

  @Test
  void shouldNotSetCleanupDateOnLeadPartition() {
    // given
    final var record = createRecord(2, 2);

    // when
    handler.export(record);

    // then
    assertThat(createdBatchOperation().historyCleanupDate()).isNull();
  }

  private BatchOperationDbModel createdBatchOperation() {
    final var captor = ArgumentCaptor.forClass(BatchOperationDbModel.class);
    verify(batchOperationWriter).create(captor.capture());
    return captor.getValue();
  }

  private Record<BatchOperationCreationRecordValue> createRecord(
      final int leadPartitionId, final int partitionId) {
    return factory.generateRecord(
        ValueType.BATCH_OPERATION_CREATION,
        b ->
            b.withIntent(BatchOperationIntent.CREATED)
                .withKey(Protocol.encodePartitionId(leadPartitionId, 42L))
                .withPartitionId(partitionId)
                .withValue(
                    ImmutableBatchOperationCreationRecordValue.builder()
                        .from(factory.generateObject(BatchOperationCreationRecordValue.class))
                        .withBatchOperationType(BatchOperationType.RESOLVE_INCIDENT)
                        .build()));
  }
}
