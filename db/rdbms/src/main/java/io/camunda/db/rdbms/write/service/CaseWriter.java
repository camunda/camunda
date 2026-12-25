/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.service;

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

public class CaseWriter extends ProcessInstanceDependant implements RdbmsWriter {

  private final ExecutionQueue executionQueue;

  public CaseWriter(final ExecutionQueue executionQueue, final CaseMapper mapper) {
    super(mapper);
    this.executionQueue = executionQueue;
  }

  public void create(final CaseDbModel caseDbModel) {
    enqueue(WriteStatementType.INSERT, caseDbModel.caseKey(), "CaseMapper.insert", caseDbModel);
  }

  public void updateState(final long caseKey, final CaseState state) {
    enqueue(
        WriteStatementType.UPDATE,
        caseKey,
        "CaseMapper.updateState",
        new CaseStateDto(caseKey, state));
  }

  public void updateBusinessId(final long caseKey, final String businessId) {
    enqueue(
        WriteStatementType.UPDATE,
        caseKey,
        "CaseMapper.updateBusinessId",
        new CaseBusinessIdDto(caseKey, businessId));
  }

  public void createStage(final CaseStageDbModel stage) {
    enqueue(WriteStatementType.INSERT, stage.caseKey(), "CaseMapper.insertStage", stage);
    if (!stage.nextStageIds().isEmpty()) {
      enqueue(WriteStatementType.INSERT, stage.caseKey(), "CaseMapper.insertStageNext", stage);
    }
  }

  public void updateStageState(
      final long caseKey, final String elementId, final CaseStageState state) {
    enqueue(
        WriteStatementType.UPDATE,
        caseKey,
        "CaseMapper.updateStageState",
        new CaseStageStateDto(caseKey, elementId, state));
  }

  public void updateProcessDefinitionId(final long caseKey, final String processDefinitionId) {
    enqueue(
        WriteStatementType.UPDATE,
        caseKey,
        "CaseMapper.updateProcessDefinitionId",
        new CaseProcessDefinitionIdDto(caseKey, processDefinitionId));
  }

  /** Overwrites the stage, then replaces its next stages, so none survives a shrinking list. */
  public void migrateStage(final CaseStageDbModel stage) {
    final var key = new CaseStageKeyDto(stage.caseKey(), stage.elementId());
    enqueue(WriteStatementType.UPDATE, stage.caseKey(), "CaseMapper.updateStage", stage);
    enqueue(WriteStatementType.DELETE, stage.caseKey(), "CaseMapper.deleteStageNext", key);
    if (!stage.nextStageIds().isEmpty()) {
      enqueue(WriteStatementType.INSERT, stage.caseKey(), "CaseMapper.insertStageNext", stage);
    }
  }

  public void deleteStage(final long caseKey, final String elementId) {
    enqueue(
        WriteStatementType.DELETE,
        caseKey,
        "CaseMapper.deleteStage",
        new CaseStageKeyDto(caseKey, elementId));
  }

  private void enqueue(
      final WriteStatementType type,
      final long caseKey,
      final String statement,
      final Object parameter) {
    executionQueue.executeInQueue(
        new QueueItem(
            ContextType.CASE, type, caseKey, "io.camunda.db.rdbms.sql." + statement, parameter));
  }
}
