/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import static io.camunda.exporter.utils.ExporterUtil.emptyToNull;
import static io.camunda.exporter.utils.ExporterUtil.tenantOrDefault;
import static io.camunda.exporter.utils.ExporterUtil.toOffsetDateTime;

import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.entities.comment.CommentEntity;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommentIntent;
import io.camunda.zeebe.protocol.record.value.CommentRecordValue;
import java.time.Instant;
import java.util.List;

public class CommentHandler
    implements OrdinalIndexExportHandler<CommentEntity, CommentRecordValue> {

  private final String indexName;

  public CommentHandler(final String indexName) {
    this.indexName = indexName;
  }

  @Override
  public ValueType getHandledValueType() {
    return ValueType.COMMENT;
  }

  @Override
  public Class<CommentEntity> getEntityType() {
    return CommentEntity.class;
  }

  @Override
  public boolean handlesRecord(final Record<CommentRecordValue> record) {
    return record.getIntent() == CommentIntent.CREATED;
  }

  @Override
  public List<String> generateIds(final Record<CommentRecordValue> record) {
    return List.of(String.valueOf(record.getKey()));
  }

  @Override
  public CommentEntity createNewEntity(final String id) {
    return new CommentEntity().setId(id);
  }

  @Override
  public void updateEntity(final Record<CommentRecordValue> record, final CommentEntity entity) {
    final var value = record.getValue();
    entity
        .setKey(record.getKey())
        .setPartitionId(record.getPartitionId())
        .setProcessInstanceKey(value.getProcessInstanceKey())
        .setRootProcessInstanceKey(value.getRootProcessInstanceKey())
        .setProcessDefinitionKey(value.getProcessDefinitionKey())
        .setBpmnProcessId(value.getBpmnProcessId())
        .setTenantId(tenantOrDefault(value.getTenantId()))
        .setContent(value.getContent())
        .setCreatorId(emptyToNull(value.getCreatorId()))
        .setCreatorType(emptyToNull(value.getCreatorType()))
        .setCreationDate(toOffsetDateTime(Instant.ofEpochMilli(record.getTimestamp())));
  }

  @Override
  public void flush(
      final TargetIndex index, final CommentEntity entity, final BatchRequest batchRequest) {
    batchRequest.add(index, entity);
  }

  @Override
  public String getIndexName() {
    return indexName;
  }
}
