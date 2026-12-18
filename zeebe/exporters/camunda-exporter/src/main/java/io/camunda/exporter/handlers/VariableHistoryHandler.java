/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryActorType;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryEntity;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryOperationType;
import io.camunda.zeebe.exporter.common.auditlog.AuditLogConfiguration;
import io.camunda.zeebe.exporter.common.variablehistory.VariableHistory;
import io.camunda.zeebe.exporter.common.variablehistory.VariableHistoryEntry;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes one document per recorded variable change to the variable history. The variable handler
 * keeps writing the current value, which this handler does not replace.
 */
@NullMarked
public class VariableHistoryHandler
    implements OrdinalIndexExportHandler<VariableHistoryEntity, VariableRecordValue> {

  private final String indexName;
  private final int variableSizeThreshold;
  private final AuditLogConfiguration auditLogConfiguration;
  // a cut that fails for every collection update must not warn on each of them
  private final Logger cutFailureLog =
      new ThrottledLogger(
          LoggerFactory.getLogger(VariableHistoryHandler.class), Duration.ofMinutes(1));

  public VariableHistoryHandler(
      final String indexName,
      final int variableSizeThreshold,
      final AuditLogConfiguration auditLogConfiguration) {
    this.indexName = indexName;
    this.variableSizeThreshold = variableSizeThreshold;
    this.auditLogConfiguration = auditLogConfiguration;
  }

  @Override
  public ValueType getHandledValueType() {
    return ValueType.VARIABLE;
  }

  @Override
  public Class<VariableHistoryEntity> getEntityType() {
    return VariableHistoryEntity.class;
  }

  @Override
  public boolean handlesRecord(final Record<VariableRecordValue> record) {
    return VariableHistory.isRecorded(record, auditLogConfiguration);
  }

  /**
   * The partition and the log position identify the event, so an event that is exported again
   * overwrites its document. This is the document id only, the sort key is {@code
   * variableHistoryItemKey}.
   */
  @Override
  public List<String> generateIds(final Record<VariableRecordValue> record) {
    return List.of(record.getPartitionId() + "-" + record.getPosition());
  }

  @Override
  public VariableHistoryEntity createNewEntity(final String id) {
    return new VariableHistoryEntity().setId(id);
  }

  @Override
  public void updateEntity(
      final Record<VariableRecordValue> record, final VariableHistoryEntity entity) {
    final var historyEntry = VariableHistoryEntry.of(record, cutFailureLog);

    // the enums of the entry share their names with the document enums, and the variable operation
    // type with the protocol enum, so they are mapped by name
    entity
        .setVariableHistoryItemKey(historyEntry.variableHistoryItemKey())
        .setVariableKey(historyEntry.variableKey())
        .setName(historyEntry.name())
        .setScopeKey(historyEntry.scopeKey())
        .setProcessInstanceKey(historyEntry.processInstanceKey())
        .setRootProcessInstanceKey(historyEntry.rootProcessInstanceKey())
        .setProcessDefinitionKey(historyEntry.processDefinitionKey())
        .setProcessDefinitionId(historyEntry.processDefinitionId())
        .setTenantId(historyEntry.tenantId())
        .setStorageOrdinal(historyEntry.storageOrdinal())
        .setTimestamp(historyEntry.timestamp())
        .setOperationType(VariableHistoryOperationType.valueOf(historyEntry.operationType().name()))
        .setVariableOperationType(
            VariableOperationType.valueOf(historyEntry.variableOperationType().name()))
        .setElementInstanceKey(historyEntry.elementInstanceKey())
        .setElementId(historyEntry.elementId())
        .setActorType(VariableHistoryActorType.valueOf(historyEntry.actorType().name()))
        .setActorId(historyEntry.actorId())
        .setAgentElementId(historyEntry.agentElementId())
        .setItemIndex(historyEntry.itemIndex());

    // a preview above the threshold, as in the variable handler. A filled output collection item
    // gets the same rule.
    final var value = historyEntry.value();
    if (value.length() > variableSizeThreshold) {
      entity.setValue(value.substring(0, variableSizeThreshold));
      entity.setFullValue(value);
      entity.setIsPreview(true);
    } else {
      entity.setValue(value);
      entity.setFullValue(null);
      entity.setIsPreview(false);
    }
  }

  @Override
  public void flush(
      final TargetIndex index,
      final VariableHistoryEntity entity,
      final BatchRequest batchRequest) {
    batchRequest.add(index, entity);
  }

  @Override
  public String getIndexName() {
    return indexName;
  }
}
