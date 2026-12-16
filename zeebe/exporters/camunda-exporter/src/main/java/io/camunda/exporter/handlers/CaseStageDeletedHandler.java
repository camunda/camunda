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
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import java.util.List;

/**
 * Deletes the child document of a stage that was removed from its case, e.g. because the migration
 * target has no such stage. It only sets what the delete needs, as the batch writer shares the
 * cached entity with {@link CaseStageHandler}.
 */
public class CaseStageDeletedHandler
    implements OrdinalIndexExportHandler<CaseStageEntity, CaseStageRecordValue> {

  private final String indexName;

  public CaseStageDeletedHandler(final String indexName) {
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
    return record.getIntent() == CaseStageIntent.DELETED;
  }

  @Override
  public List<String> generateIds(final Record<CaseStageRecordValue> record) {
    final var value = record.getValue();
    return List.of(value.getCaseKey() + "-" + value.getElementId());
  }

  @Override
  public CaseStageEntity createNewEntity(final String id) {
    return new CaseStageEntity().setId(id);
  }

  @Override
  public void updateEntity(
      final Record<CaseStageRecordValue> record, final CaseStageEntity entity) {
    final var value = record.getValue();
    entity.setCaseKey(value.getCaseKey()).setElementId(value.getElementId());
  }

  @Override
  public void flush(
      final TargetIndex index, final CaseStageEntity entity, final BatchRequest batchRequest)
      throws PersistenceException {
    batchRequest.deleteWithRouting(index, entity.getId(), String.valueOf(entity.getCaseKey()));
  }

  @Override
  public String getIndexName() {
    return indexName;
  }
}
