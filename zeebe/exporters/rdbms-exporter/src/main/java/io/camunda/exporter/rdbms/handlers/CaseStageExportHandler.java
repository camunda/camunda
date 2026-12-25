/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms.handlers;

import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.db.rdbms.write.service.CaseWriter;
import io.camunda.exporter.rdbms.RdbmsExportHandler;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import java.util.List;
import java.util.Set;

/**
 * Exports {@code CASE_STAGE} records to the case stage tables: {@code CREATED} inserts the stage
 * with its next stages, the other intents update the state of the stage.
 */
public class CaseStageExportHandler implements RdbmsExportHandler<CaseStageRecordValue> {

  private static final Set<CaseStageIntent> EXPORTABLE_INTENTS =
      Set.of(
          CaseStageIntent.CREATED,
          CaseStageIntent.ACTIVATED,
          CaseStageIntent.COMPLETED,
          CaseStageIntent.TERMINATED,
          CaseStageIntent.MIGRATED,
          CaseStageIntent.DELETED);

  private final CaseWriter caseWriter;

  public CaseStageExportHandler(final CaseWriter caseWriter) {
    this.caseWriter = caseWriter;
  }

  @Override
  public boolean canExport(final Record<CaseStageRecordValue> record) {
    return record.getIntent() instanceof final CaseStageIntent intent
        && EXPORTABLE_INTENTS.contains(intent);
  }

  @Override
  public void export(final Record<CaseStageRecordValue> record) {
    final var value = record.getValue();
    final var state = CaseStageState.valueOf(value.getState().name());

    switch ((CaseStageIntent) record.getIntent()) {
      case CREATED -> caseWriter.createStage(toDbModel(value, state));
      case MIGRATED -> caseWriter.migrateStage(toDbModel(value, state));
      case DELETED -> caseWriter.deleteStage(value.getCaseKey(), value.getElementId());
      default -> caseWriter.updateStageState(value.getCaseKey(), value.getElementId(), state);
    }
  }

  private static CaseStageDbModel toDbModel(
      final CaseStageRecordValue value, final CaseStageState state) {
    return new CaseStageDbModel.CaseStageDbModelBuilder()
        .caseKey(value.getCaseKey())
        .elementId(value.getElementId())
        .name(value.getName())
        .start(value.isStart())
        .alternative(value.isAlternative())
        .state(state)
        .nextStageIds(List.copyOf(value.getNextStageIds()))
        .build();
  }
}
