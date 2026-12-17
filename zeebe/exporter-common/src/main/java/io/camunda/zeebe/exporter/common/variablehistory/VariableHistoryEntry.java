/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.common.variablehistory;

import io.camunda.search.entities.AuditLogEntity.AuditLogActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import io.camunda.zeebe.exporter.common.utils.StorageOrdinalUtil;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.util.DateUtil;
import java.time.OffsetDateTime;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * The fields of one variable history row, built from a variable event. Each exporter turns it into
 * its own storage model, so all of them store the same fields the same way.
 *
 * <p>The entry holds the value uncut. Each store cuts it to its own limit.
 *
 * @param variableHistoryItemKey the sort key, built with {@link Protocol#encodePartitionId}
 * @param value the whole value, or only the filled item of an output collection
 * @param itemIndex the zero-based index of the filled item, or null when value is the whole value
 * @param storageOrdinal the storage ordinal, or null when the record is not ordinal controlled
 * @param elementInstanceKey the causing element instance, or null for an event from before the
 *     upgrade
 * @param elementId the causing element ID, or null for an event from before the upgrade
 * @param actorId the user name or client ID, or null for an actor without an identity
 * @param agentElementId the BPMN element ID of the AI agent, or null unless a user or client acted
 *     for an agent
 */
@NullMarked
public record VariableHistoryEntry(
    long variableHistoryItemKey,
    long variableKey,
    String name,
    String value,
    @Nullable Integer itemIndex,
    long scopeKey,
    long processInstanceKey,
    @Nullable Long rootProcessInstanceKey,
    long processDefinitionKey,
    String processDefinitionId,
    String tenantId,
    @Nullable Integer storageOrdinal,
    OffsetDateTime timestamp,
    VariableHistoryItemOperationType operationType,
    VariableHistoryItemVariableOperationType variableOperationType,
    @Nullable Long elementInstanceKey,
    @Nullable String elementId,
    VariableHistoryItemActorType actorType,
    @Nullable String actorId,
    @Nullable String agentElementId) {

  /**
   * Builds the entry of a variable event that {@link VariableHistory#isRecorded} accepts. A missing
   * root process instance or causing element is null, and an empty tenant is the default tenant. An
   * output collection item that cannot be cut is logged to {@code log}.
   */
  public static VariableHistoryEntry of(
      final Record<VariableRecordValue> record, final Logger log) {
    final var recordValue = record.getValue();
    final var source = recordValue.getSource();
    final var actor = VariableHistory.actorOf(record);
    final var historyValue = VariableHistory.valueOf(record, log);

    return new VariableHistoryEntry(
        Protocol.encodePartitionId(record.getPartitionId(), record.getPosition()),
        record.getKey(),
        recordValue.getName(),
        historyValue.value(),
        historyValue.itemIndex(),
        recordValue.getScopeKey(),
        recordValue.getProcessInstanceKey(),
        recordValue.getRootProcessInstanceKey() > 0
            ? recordValue.getRootProcessInstanceKey()
            : null,
        recordValue.getProcessDefinitionKey(),
        recordValue.getBpmnProcessId(),
        tenantOrDefault(recordValue.getTenantId()),
        StorageOrdinalUtil.ordinalIfOrdinalControlled(recordValue),
        DateUtil.toOffsetDateTime(record.getTimestamp()),
        record.getIntent() == VariableIntent.CREATED
            ? VariableHistoryItemOperationType.CREATE
            : VariableHistoryItemOperationType.UPDATE,
        // the guard test of VariableHistory keeps every stored type in the search enum
        VariableHistoryItemVariableOperationType.valueOf(
            VariableHistory.operationTypeOf(record).name()),
        // an event from before the upgrade has a type but no causing element, which the protocol
        // reports as -1 and an empty string
        source.getElementInstanceKey() < 0 ? null : source.getElementInstanceKey(),
        emptyToNull(source.getElementId()),
        actorTypeOf(actor.type()),
        actor.id(),
        actor.agentElementId());
  }

  private static @Nullable String emptyToNull(final @Nullable String value) {
    return value == null || value.isEmpty() ? null : value;
  }

  private static String tenantOrDefault(final @Nullable String tenantId) {
    return tenantId == null || tenantId.isEmpty()
        ? TenantOwned.DEFAULT_TENANT_IDENTIFIER
        : tenantId;
  }

  private static VariableHistoryItemActorType actorTypeOf(final AuditLogActorType type) {
    return switch (type) {
      case USER -> VariableHistoryItemActorType.USER;
      case CLIENT -> VariableHistoryItemActorType.CLIENT;
      case ENGINE -> VariableHistoryItemActorType.ENGINE;
      // An anonymous change is not recorded, so only the unknown actor can get here. Mapping it
      // instead of throwing keeps a mistake in the check from blocking the exporter.
      case UNKNOWN, ANONYMOUS -> VariableHistoryItemActorType.UNKNOWN;
    };
  }
}
