/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.exporter.utils.ExporterUtil;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import io.camunda.webapps.schema.entities.cases.CaseState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import java.util.List;
import java.util.Set;

/**
 * Exports the cases. Every case event carries the full case, so each handled event overwrites the
 * whole case document and there is nothing to merge. The stages are separate child documents,
 * written by the {@link CaseStageHandler}.
 */
public class CaseHandler implements OrdinalIndexExportHandler<CaseEntity, CaseRecordValue> {

  private static final Set<CaseIntent> HANDLED_INTENTS =
      Set.of(
          CaseIntent.CREATED,
          CaseIntent.BUSINESS_ID_ASSIGNED,
          CaseIntent.SUSPENDED,
          CaseIntent.RESUMED,
          CaseIntent.COMPLETED,
          CaseIntent.TERMINATED,
          CaseIntent.MIGRATED);

  private final String indexName;

  public CaseHandler(final String indexName) {
    this.indexName = indexName;
  }

  @Override
  public ValueType getHandledValueType() {
    return ValueType.CASE;
  }

  @Override
  public Class<CaseEntity> getEntityType() {
    return CaseEntity.class;
  }

  @Override
  public boolean handlesRecord(final Record<CaseRecordValue> record) {
    return HANDLED_INTENTS.contains(record.getIntent());
  }

  @Override
  public List<String> generateIds(final Record<CaseRecordValue> record) {
    return List.of(String.valueOf(record.getValue().getCaseKey()));
  }

  @Override
  public CaseEntity createNewEntity(final String id) {
    return new CaseEntity().setId(id);
  }

  @Override
  public void updateEntity(final Record<CaseRecordValue> record, final CaseEntity entity) {
    final CaseRecordValue value = record.getValue();
    entity
        .setCaseKey(value.getCaseKey())
        .setProcessInstanceKey(value.getProcessInstanceKey())
        .setRootProcessInstanceKey(value.getProcessInstanceKey())
        .setProcessDefinitionId(value.getBpmnProcessId())
        .setTenantId(value.getTenantId())
        .setPartitionId(record.getPartitionId())
        .setBusinessId(ExporterUtil.emptyToNull(value.getBusinessId()))
        .setTitle(ExporterUtil.emptyToNull(value.getTitle()))
        .setState(mapState(value.getState()))
        .setJoin(new CaseJoinRelation(CaseTemplate.CASE_JOIN_RELATION));
  }

  @Override
  public void flush(
      final TargetIndex index, final CaseEntity entity, final BatchRequest batchRequest)
      throws PersistenceException {
    batchRequest.add(index, entity);
  }

  @Override
  public String getIndexName() {
    return indexName;
  }

  private static CaseState mapState(final CaseLifecycleState state) {
    return CaseState.valueOf(state.name());
  }
}
