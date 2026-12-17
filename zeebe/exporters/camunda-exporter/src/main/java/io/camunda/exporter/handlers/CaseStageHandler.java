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
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.webapps.schema.entities.cases.CaseStageState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import java.util.List;
import java.util.Set;

/**
 * Exports the stages of the cases as child documents of the case document. Every stage record
 * carries the full stage, so each handled record overwrites the whole stage document and there is
 * nothing to merge.
 */
public class CaseStageHandler
    implements OrdinalIndexExportHandler<CaseStageEntity, CaseStageRecordValue> {

  private static final Set<CaseStageIntent> HANDLED_INTENTS =
      Set.of(
          CaseStageIntent.CREATED,
          CaseStageIntent.ACTIVATED,
          CaseStageIntent.COMPLETED,
          CaseStageIntent.TERMINATED,
          CaseStageIntent.MIGRATED);

  private final String indexName;

  public CaseStageHandler(final String indexName) {
    this.indexName = indexName;
  }

  @Override
  public ValueType getHandledValueType() {
    return ValueType.CASE_STAGE;
  }

  @Override
  public Class<CaseStageEntity> getEntityType() {
    return CaseStageEntity.class;
  }

  @Override
  public boolean handlesRecord(final Record<CaseStageRecordValue> record) {
    return HANDLED_INTENTS.contains(record.getIntent());
  }

  @Override
  public List<String> generateIds(final Record<CaseStageRecordValue> record) {
    final CaseStageRecordValue value = record.getValue();
    return List.of(value.getCaseKey() + "-" + value.getElementId());
  }

  @Override
  public CaseStageEntity createNewEntity(final String id) {
    return new CaseStageEntity().setId(id);
  }

  @Override
  public void updateEntity(
      final Record<CaseStageRecordValue> record, final CaseStageEntity entity) {
    final CaseStageRecordValue value = record.getValue();
    entity
        .setCaseKey(value.getCaseKey())
        .setElementId(value.getElementId())
        .setName(value.getName())
        .setStart(value.isStart())
        .setAlternative(value.isAlternative())
        .setState(CaseStageState.valueOf(value.getState().name()))
        .setNextStageIds(List.copyOf(value.getNextStageIds()))
        .setProcessInstanceKey(value.getProcessInstanceKey())
        .setRootProcessInstanceKey(value.getProcessInstanceKey())
        .setProcessDefinitionId(value.getBpmnProcessId())
        .setTenantId(value.getTenantId())
        .setPartitionId(record.getPartitionId())
        .setJoin(new CaseJoinRelation(CaseTemplate.STAGE_JOIN_RELATION, value.getCaseKey()));
  }

  @Override
  public void flush(
      final TargetIndex index, final CaseStageEntity entity, final BatchRequest batchRequest)
      throws PersistenceException {
    // routed by the case key, so that the stage lands on the shard of its case, which a join needs
    batchRequest.addWithRouting(index, entity, String.valueOf(entity.getCaseKey()));
  }

  @Override
  public String getIndexName() {
    return indexName;
  }
}
