/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.cases;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbForeignKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.mutable.MutableCaseState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public final class DbCaseState implements MutableCaseState {

  private final DbLong caseKey = new DbLong();
  private final CaseRecordDbValue caseValue = new CaseRecordDbValue();
  private final ColumnFamily<DbLong, CaseRecordDbValue> caseColumnFamily;

  private final DbLong rootProcessInstanceKey = new DbLong();
  private final DbForeignKey<DbLong> fkCaseKey = new DbForeignKey<>(caseKey, ZbColumnFamilies.CASE);
  private final ColumnFamily<DbLong, DbForeignKey<DbLong>> caseKeyByRootProcessInstanceKey;

  private final DbString stageElementId = new DbString();
  private final DbCompositeKey<DbLong, DbString> caseKeyAndStageElementId =
      new DbCompositeKey<>(caseKey, stageElementId);
  private final CaseStageRecordDbValue stageValue = new CaseStageRecordDbValue();
  private final ColumnFamily<DbCompositeKey<DbLong, DbString>, CaseStageRecordDbValue>
      stageColumnFamily;

  public DbCaseState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    caseColumnFamily =
        zeebeDb.createColumnFamily(ZbColumnFamilies.CASE, transactionContext, caseKey, caseValue);
    caseKeyByRootProcessInstanceKey =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.CASE_KEY_BY_ROOT_PROCESS_INSTANCE_KEY,
            transactionContext,
            rootProcessInstanceKey,
            fkCaseKey);
    stageColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.CASE_STAGE, transactionContext, caseKeyAndStageElementId, stageValue);
  }

  @Override
  public void createCase(final CaseRecord caseRecord) {
    caseKey.wrapLong(caseRecord.getCaseKey());
    caseValue.setRecord(caseRecord);
    caseColumnFamily.insert(caseKey, caseValue);

    rootProcessInstanceKey.wrapLong(caseRecord.getProcessInstanceKey());
    caseKeyByRootProcessInstanceKey.insert(rootProcessInstanceKey, fkCaseKey);
  }

  @Override
  public void updateCase(final CaseRecord caseRecord) {
    caseKey.wrapLong(caseRecord.getCaseKey());
    caseValue.setRecord(caseRecord);
    caseColumnFamily.update(caseKey, caseValue);
  }

  @Override
  public @Nullable CaseRecord getCase(final long caseKey) {
    this.caseKey.wrapLong(caseKey);
    final var stored = caseColumnFamily.get(this.caseKey, CaseRecordDbValue::new);
    return stored == null ? null : stored.getRecord();
  }

  @Override
  public @Nullable CaseRecord getCaseByProcessInstanceKey(final long processInstanceKey) {
    rootProcessInstanceKey.wrapLong(processInstanceKey);
    final var foreignKey = caseKeyByRootProcessInstanceKey.get(rootProcessInstanceKey);
    if (foreignKey == null) {
      return null;
    }

    return getCase(foreignKey.inner().getValue());
  }

  @Override
  public void createStage(final CaseStageRecord caseStageRecord) {
    caseKey.wrapLong(caseStageRecord.getCaseKey());
    stageElementId.wrapString(caseStageRecord.getElementId());
    stageValue.setRecord(caseStageRecord);
    stageColumnFamily.insert(caseKeyAndStageElementId, stageValue);
  }

  @Override
  public void updateStageState(
      final long caseKey, final String elementId, final CaseStageState state) {
    this.caseKey.wrapLong(caseKey);
    stageElementId.wrapString(elementId);
    final var stored = stageColumnFamily.get(caseKeyAndStageElementId);
    if (stored == null) {
      return;
    }
    stored.getRecord().setState(state);
    stageColumnFamily.update(caseKeyAndStageElementId, stored);
  }

  @Override
  public void updateStage(final CaseStageRecord caseStageRecord) {
    caseKey.wrapLong(caseStageRecord.getCaseKey());
    stageElementId.wrapString(caseStageRecord.getElementId());
    stageValue.setRecord(caseStageRecord);
    stageColumnFamily.update(caseKeyAndStageElementId, stageValue);
  }

  @Override
  public void deleteStage(final long caseKey, final String elementId) {
    this.caseKey.wrapLong(caseKey);
    stageElementId.wrapString(elementId);
    stageColumnFamily.deleteExisting(caseKeyAndStageElementId);
  }

  @Override
  public void deleteCase(final long caseKey) {
    this.caseKey.wrapLong(caseKey);
    final var stored = caseColumnFamily.get(this.caseKey, CaseRecordDbValue::new);
    if (stored != null) {
      rootProcessInstanceKey.wrapLong(stored.getRecord().getProcessInstanceKey());
      caseKeyByRootProcessInstanceKey.deleteExisting(rootProcessInstanceKey);
    }
    caseColumnFamily.deleteExisting(this.caseKey);

    stageColumnFamily.whileEqualPrefix(
        this.caseKey,
        (key, value) -> {
          stageColumnFamily.deleteExisting(key);
        });
  }

  @Override
  public @Nullable CaseStageRecord getStage(final long caseKey, final String elementId) {
    this.caseKey.wrapLong(caseKey);
    stageElementId.wrapString(elementId);
    final var stored = stageColumnFamily.get(caseKeyAndStageElementId, CaseStageRecordDbValue::new);
    return stored == null ? null : stored.getRecord();
  }

  @Override
  public List<CaseStageRecord> getStages(final long caseKey) {
    this.caseKey.wrapLong(caseKey);
    final var stages = new ArrayList<CaseStageRecord>();
    stageColumnFamily.whileEqualPrefix(
        this.caseKey,
        (key, value) -> {
          final var stage = new CaseStageRecord();
          stage.copyFrom(value.getRecord());
          stages.add(stage);
        });
    return stages;
  }
}
