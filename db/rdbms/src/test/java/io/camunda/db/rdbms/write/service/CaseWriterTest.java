/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.service;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.camunda.db.rdbms.sql.CaseMapper;
import io.camunda.db.rdbms.sql.CaseMapper.CaseBusinessIdDto;
import io.camunda.db.rdbms.sql.CaseMapper.CaseProcessDefinitionIdDto;
import io.camunda.db.rdbms.sql.CaseMapper.CaseStageKeyDto;
import io.camunda.db.rdbms.sql.CaseMapper.CaseStageStateDto;
import io.camunda.db.rdbms.sql.CaseMapper.CaseStateDto;
import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.db.rdbms.write.queue.ContextType;
import io.camunda.db.rdbms.write.queue.ExecutionQueue;
import io.camunda.db.rdbms.write.queue.QueueItem;
import io.camunda.db.rdbms.write.queue.WriteStatementType;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import java.util.List;
import org.junit.jupiter.api.Test;

class CaseWriterTest {

  private static final long CASE_KEY = 123L;

  private final ExecutionQueue executionQueue = mock(ExecutionQueue.class);
  private final CaseWriter writer = new CaseWriter(executionQueue, mock(CaseMapper.class));

  @Test
  void shouldCreateCase() {
    final var model =
        new CaseDbModel(
            CASE_KEY, 1L, 2L, "process1", "<default>", "biz", "title", CaseState.ACTIVE, 1);

    writer.create(model);

    verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.INSERT,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.insert",
                    model)));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldUpdateState() {
    writer.updateState(CASE_KEY, CaseState.COMPLETED);

    verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.UPDATE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.updateState",
                    new CaseStateDto(CASE_KEY, CaseState.COMPLETED))));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldUpdateBusinessId() {
    writer.updateBusinessId(CASE_KEY, "new-biz");

    verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.UPDATE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.updateBusinessId",
                    new CaseBusinessIdDto(CASE_KEY, "new-biz"))));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldCreateStageWithNextStages() {
    final var stage =
        new CaseStageDbModel(
            CASE_KEY, "stage1", "Stage 1", true, false, CaseStageState.ACTIVE, List.of("a", "b"));

    writer.createStage(stage);

    final var inOrder = inOrder(executionQueue);
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.INSERT,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.insertStage",
                    stage)));
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.INSERT,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.insertStageNext",
                    stage)));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldNotInsertStageNextWhenNoNextStages() {
    final var stage =
        new CaseStageDbModel(
            CASE_KEY, "stage1", "Stage 1", true, false, CaseStageState.NOT_STARTED, List.of());

    writer.createStage(stage);

    verify(executionQueue, times(1))
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.INSERT,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.insertStage",
                    stage)));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldUpdateStageState() {
    writer.updateStageState(CASE_KEY, "stage1", CaseStageState.COMPLETED);

    verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.UPDATE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.updateStageState",
                    new CaseStageStateDto(CASE_KEY, "stage1", CaseStageState.COMPLETED))));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldUpdateProcessDefinitionId() {
    writer.updateProcessDefinitionId(CASE_KEY, "target-process");

    verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.UPDATE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.updateProcessDefinitionId",
                    new CaseProcessDefinitionIdDto(CASE_KEY, "target-process"))));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldMigrateStageAndReplaceItsNextStages() {
    final var stage =
        new CaseStageDbModel(
            CASE_KEY, "stage1", "Stage 1", true, false, CaseStageState.ACTIVE, List.of("a", "b"));

    writer.migrateStage(stage);

    final var inOrder = inOrder(executionQueue);
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.UPDATE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.updateStage",
                    stage)));
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.DELETE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.deleteStageNext",
                    new CaseStageKeyDto(CASE_KEY, "stage1"))));
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.INSERT,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.insertStageNext",
                    stage)));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldMigrateStageWithoutNextStages() {
    final var stage =
        new CaseStageDbModel(
            CASE_KEY, "stage1", "Stage 1", true, false, CaseStageState.ACTIVE, List.of());

    writer.migrateStage(stage);

    final var inOrder = inOrder(executionQueue);
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.UPDATE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.updateStage",
                    stage)));
    inOrder
        .verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.DELETE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.deleteStageNext",
                    new CaseStageKeyDto(CASE_KEY, "stage1"))));
    verifyNoMoreInteractions(executionQueue);
  }

  @Test
  void shouldDeleteStage() {
    writer.deleteStage(CASE_KEY, "stage1");

    verify(executionQueue)
        .executeInQueue(
            eq(
                new QueueItem(
                    ContextType.CASE,
                    WriteStatementType.DELETE,
                    CASE_KEY,
                    "io.camunda.db.rdbms.sql.CaseMapper.deleteStage",
                    new CaseStageKeyDto(CASE_KEY, "stage1"))));
    verifyNoMoreInteractions(executionQueue);
  }
}
