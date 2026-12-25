/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.db.rdbms.config.VendorDatabaseProperties;
import io.camunda.db.rdbms.sql.VariableHistoryMapper;
import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.RdbmsWriterConfig.InsertBatchingConfig;
import io.camunda.db.rdbms.write.RdbmsWriterMetrics;
import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.queue.BatchInsertDto;
import io.camunda.db.rdbms.write.queue.ContextType;
import io.camunda.db.rdbms.write.queue.DefaultExecutionQueue;
import io.camunda.db.rdbms.write.queue.ExecutionQueue;
import io.camunda.db.rdbms.write.queue.QueueItem;
import io.camunda.db.rdbms.write.queue.WriteStatementType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import java.sql.Connection;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.TransactionIsolationLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class VariableHistoryWriterTest {

  private static final String INSERT_STATEMENT =
      "io.camunda.db.rdbms.sql.VariableHistoryMapper.insert";

  private final ExecutionQueue executionQueue = mock(ExecutionQueue.class);
  private final VariableHistoryMapper mapper = mock(VariableHistoryMapper.class);
  private final VendorDatabaseProperties vendorDatabaseProperties =
      mock(VendorDatabaseProperties.class);

  @BeforeEach
  void setup() {
    when(vendorDatabaseProperties.variableValuePreviewSize()).thenReturn(1000);
    when(vendorDatabaseProperties.charColumnMaxBytes()).thenReturn(null);
  }

  @Test
  void shouldQueueFirstEntryAsNewBatchInsert() {
    // given
    final var writer = newWriter(executionQueue, 50);
    final var entry = newHistoryEntry(11L, 42L, "value");

    // when
    writer.create(entry);

    // then
    final var queueItem = ArgumentCaptor.forClass(QueueItem.class);
    verify(executionQueue).executeInQueue(queueItem.capture());
    assertThat(queueItem.getValue().contextType()).isEqualTo(ContextType.VARIABLE_HISTORY);
    assertThat(queueItem.getValue().statementType()).isEqualTo(WriteStatementType.INSERT);
    assertThat(queueItem.getValue().id()).isEqualTo(11L);
    assertThat(queueItem.getValue().statementId()).isEqualTo(INSERT_STATEMENT);
    assertThat(insertedRows(queueItem.getValue())).containsExactly(entry);
  }

  @Test
  void shouldCutValueToVendorLimits() {
    // given
    when(vendorDatabaseProperties.variableValuePreviewSize()).thenReturn(5);
    final var writer = newWriter(executionQueue, 50);

    // when
    writer.create(newHistoryEntry(11L, 42L, "0123456789"));

    // then
    final var queueItem = ArgumentCaptor.forClass(QueueItem.class);
    verify(executionQueue).executeInQueue(queueItem.capture());
    assertThat(insertedRows(queueItem.getValue()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.value()).isEqualTo("01234");
              assertThat(row.fullValue()).isEqualTo("0123456789");
              assertThat(row.isPreview()).isTrue();
            });
  }

  @Test
  void shouldCutValueToVendorByteLimit() {
    // given: the character limit alone would keep all ten characters, the byte limit keeps three
    when(vendorDatabaseProperties.charColumnMaxBytes()).thenReturn(7);
    final var writer = newWriter(executionQueue, 50);

    // when
    writer.create(newHistoryEntry(11L, 42L, "ä".repeat(10)));

    // then
    final var queueItem = ArgumentCaptor.forClass(QueueItem.class);
    verify(executionQueue).executeInQueue(queueItem.capture());
    assertThat(insertedRows(queueItem.getValue()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.value()).isEqualTo("äää");
              assertThat(row.fullValue()).isEqualTo("ä".repeat(10));
              assertThat(row.isPreview()).isTrue();
            });
  }

  @Test
  void shouldMergeConsecutiveEntriesUpToAuditLogBatchSize() throws Exception {
    // given: the audit log batch size is 2, the variable batch size keeps its default of 25
    final var session = mock(SqlSession.class);
    final var sqlSessionFactory = mock(SqlSessionFactory.class);
    when(sqlSessionFactory.openSession(
            ExecutorType.BATCH, TransactionIsolationLevel.READ_COMMITTED))
        .thenReturn(session);
    final var connection = mock(Connection.class);
    when(connection.getAutoCommit()).thenReturn(false);
    when(session.getConnection()).thenReturn(connection);
    final var queue =
        new DefaultExecutionQueue(sqlSessionFactory, 1, 10, 0, mock(RdbmsWriterMetrics.class));
    final var writer = newWriter(queue, 2);

    // when
    writer.create(newHistoryEntry(1L, 42L, "first"));
    writer.create(newHistoryEntry(2L, 42L, "second"));
    writer.create(newHistoryEntry(3L, 42L, "third"));
    queue.flush();

    // then
    final var parameters = ArgumentCaptor.forClass(Object.class);
    verify(session, times(2)).update(eq(INSERT_STATEMENT), parameters.capture());
    assertThat(parameters.getAllValues())
        .extracting(parameter -> ((BatchInsertDto<?>) parameter).dbModels().size())
        .containsExactly(2, 1);
  }

  private static List<VariableHistoryDbModel> insertedRows(final QueueItem queueItem) {
    final var dto = (BatchInsertDto<?>) queueItem.parameter();
    return dto.dbModels().stream().map(VariableHistoryDbModel.class::cast).toList();
  }

  private VariableHistoryWriter newWriter(
      final ExecutionQueue queue, final int auditLogInsertBatchSize) {
    final var config =
        RdbmsWriterConfig.builder()
            .insertBatchingConfig(
                InsertBatchingConfig.builder()
                    .auditLogInsertBatchSize(auditLogInsertBatchSize)
                    .build())
            .build();
    return new VariableHistoryWriter(queue, mapper, vendorDatabaseProperties, config);
  }

  private static VariableHistoryDbModel newHistoryEntry(
      final long variableHistoryItemKey, final long variableKey, final String value) {
    return new VariableHistoryDbModel.Builder()
        .variableHistoryItemKey(variableHistoryItemKey)
        .variableKey(variableKey)
        .name("var" + variableKey)
        .value(value)
        .scopeKey(3L)
        .processInstanceKey(4L)
        .processDefinitionKey(5L)
        .processDefinitionId("process1")
        .tenantId("tenant1")
        .timestamp(OffsetDateTime.parse("2026-12-14T10:00:00Z"))
        .operationType(VariableHistoryItemOperationType.CREATE)
        .variableOperationType(VariableHistoryItemVariableOperationType.API)
        .actorType(VariableHistoryItemActorType.USER)
        .build();
  }
}
