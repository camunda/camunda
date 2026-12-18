/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms.handlers;

import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.service.VariableHistoryWriter;
import io.camunda.exporter.rdbms.RdbmsExportHandler;
import io.camunda.zeebe.exporter.common.auditlog.AuditLogConfiguration;
import io.camunda.zeebe.exporter.common.variablehistory.VariableHistory;
import io.camunda.zeebe.exporter.common.variablehistory.VariableHistoryEntry;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes one row per recorded variable change to the variable history. The variable handler keeps
 * writing the current value, which this handler does not replace.
 *
 * <p>The row gets the whole value. The writer cuts it to the limits of the database.
 */
public class VariableHistoryExportHandler implements RdbmsExportHandler<VariableRecordValue> {

  private final VariableHistoryWriter variableHistoryWriter;
  private final AuditLogConfiguration auditLogConfiguration;
  // a cut that fails for every collection update must not warn on each of them
  private final Logger cutFailureLog =
      new ThrottledLogger(
          LoggerFactory.getLogger(VariableHistoryExportHandler.class), Duration.ofMinutes(1));

  public VariableHistoryExportHandler(
      final VariableHistoryWriter variableHistoryWriter,
      final AuditLogConfiguration auditLogConfiguration) {
    this.variableHistoryWriter = variableHistoryWriter;
    this.auditLogConfiguration = auditLogConfiguration;
  }

  @Override
  public boolean canExport(final Record<VariableRecordValue> record) {
    return VariableHistory.isRecorded(record, auditLogConfiguration);
  }

  @Override
  public void export(final Record<VariableRecordValue> record) {
    variableHistoryWriter.create(map(VariableHistoryEntry.of(record, cutFailureLog)));
  }

  private static VariableHistoryDbModel map(final VariableHistoryEntry entry) {
    return new VariableHistoryDbModel.Builder()
        .variableHistoryItemKey(entry.variableHistoryItemKey())
        .variableKey(entry.variableKey())
        .name(entry.name())
        .value(entry.value())
        .scopeKey(entry.scopeKey())
        .processInstanceKey(entry.processInstanceKey())
        .rootProcessInstanceKey(entry.rootProcessInstanceKey())
        .storageOrdinal(entry.storageOrdinal())
        .processDefinitionKey(entry.processDefinitionKey())
        .processDefinitionId(entry.processDefinitionId())
        .tenantId(entry.tenantId())
        .timestamp(entry.timestamp())
        .operationType(entry.operationType())
        .variableOperationType(entry.variableOperationType())
        .elementInstanceKey(entry.elementInstanceKey())
        .elementId(entry.elementId())
        .actorType(entry.actorType())
        .actorId(entry.actorId())
        .agentElementId(entry.agentElementId())
        .itemIndex(entry.itemIndex())
        .build();
  }
}
