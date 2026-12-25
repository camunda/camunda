/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms.handlers;

import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.service.CaseWriter;
import io.camunda.exporter.rdbms.RdbmsExportHandler;
import io.camunda.exporter.rdbms.utils.ExportUtil;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import java.util.Set;

/**
 * Exports {@code CASE} records to the case table: {@code CREATED} inserts the case, {@code
 * BUSINESS_ID_ASSIGNED} sets its business id, and the lifecycle intents update its state.
 */
public class CaseExportHandler implements RdbmsExportHandler<CaseRecordValue> {

  private static final Set<CaseIntent> EXPORTABLE_INTENTS =
      Set.of(
          CaseIntent.CREATED,
          CaseIntent.BUSINESS_ID_ASSIGNED,
          CaseIntent.MIGRATED,
          CaseIntent.SUSPENDED,
          CaseIntent.RESUMED,
          CaseIntent.COMPLETED,
          CaseIntent.TERMINATED);

  private final CaseWriter caseWriter;

  public CaseExportHandler(final CaseWriter caseWriter) {
    this.caseWriter = caseWriter;
  }

  @Override
  public boolean canExport(final Record<CaseRecordValue> record) {
    return record.getIntent() instanceof final CaseIntent intent
        && EXPORTABLE_INTENTS.contains(intent);
  }

  @Override
  public void export(final Record<CaseRecordValue> record) {
    final var value = record.getValue();
    final var intent = (CaseIntent) record.getIntent();
    final var state = CaseState.valueOf(value.getState().name());

    switch (intent) {
      case CREATED ->
          caseWriter.create(
              new CaseDbModel.CaseDbModelBuilder()
                  .caseKey(value.getCaseKey())
                  .processInstanceKey(value.getProcessInstanceKey())
                  // cases exist only on root process instances
                  .rootProcessInstanceKey(value.getProcessInstanceKey())
                  .processDefinitionId(value.getBpmnProcessId())
                  .tenantId(value.getTenantId())
                  .businessId(ExportUtil.emptyToNull(value.getBusinessId()))
                  .title(ExportUtil.emptyToNull(value.getTitle()))
                  .state(state)
                  .partitionId(record.getPartitionId())
                  .build());
      case BUSINESS_ID_ASSIGNED ->
          caseWriter.updateBusinessId(
              value.getCaseKey(), ExportUtil.emptyToNull(value.getBusinessId()));
      case MIGRATED ->
          caseWriter.updateProcessDefinitionId(value.getCaseKey(), value.getBpmnProcessId());
      default -> caseWriter.updateState(value.getCaseKey(), state);
    }
  }
}
