/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers.waitstate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.handlers.OrdinalIndexExportHandler;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.descriptors.template.WaitStateTemplate;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity;
import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity.PendingChange;
import io.camunda.zeebe.exporter.common.waitstate.WaitStateDetails;
import io.camunda.zeebe.exporter.common.waitstate.WaitStateTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.WaitStateRelated;
import io.camunda.zeebe.util.DateUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the wait-state index in sync with the elements entering, changing and leaving a waiting
 * state. All records of a flush batch are folded into the entity's {@link PendingChange}, so that
 * each wait state costs a single operation per batch:
 *
 * <ul>
 *   <li>{@code CREATE} indexes the whole document, including changes made later in the same batch.
 *   <li>{@code UPDATE} upserts the document, so that it is created if it was never written. Without
 *       an elementId it only updates an existing document, because a document lacking it cannot be
 *       read.
 *   <li>{@code DELETE} removes the document. It is sent even if the batch also created it, because
 *       the document may already exist when records are exported again after a restart.
 * </ul>
 *
 * @param <R> the record value type handled by the injected transformer
 */
@NullMarked
public class WaitStateHandler<R extends RecordValue & WaitStateRelated>
    implements OrdinalIndexExportHandler<WaitStateEntity, R> {

  private static final Logger LOG = LoggerFactory.getLogger(WaitStateHandler.class);

  private final String indexName;
  private final WaitStateTransformer<R> transformer;
  private final ObjectMapper objectMapper;

  public WaitStateHandler(
      final String indexName,
      final WaitStateTransformer<R> transformer,
      final ObjectMapper objectMapper) {
    this.indexName = indexName;
    this.transformer = transformer;
    this.objectMapper = objectMapper;
  }

  @Override
  public ValueType getHandledValueType() {
    return transformer.config().valueType();
  }

  @Override
  public Class<WaitStateEntity> getEntityType() {
    return WaitStateEntity.class;
  }

  @Override
  public boolean handlesRecord(final Record<R> record) {
    return transformer.triggersAdd(record)
        || transformer.triggersUpdate(record)
        || transformer.triggersRemoval(record);
  }

  @Override
  public List<String> generateIds(final Record<R> record) {
    return List.of(String.valueOf(record.getKey()));
  }

  @Override
  public WaitStateEntity createNewEntity(final String id) {
    return new WaitStateEntity().setId(id);
  }

  @Override
  public void updateEntity(final Record<R> record, final WaitStateEntity entity) {
    if (transformer.triggersRemoval(record)) {
      entity.setPendingChange(PendingChange.DELETE);
      return;
    }

    populate(record, entity);

    if (transformer.triggersAdd(record)) {
      entity
          .setStartDate(DateUtil.toOffsetDateTime(record.getTimestamp()))
          .setPendingChange(PendingChange.CREATE);
    } else if (entity.getPendingChange() == null) {
      entity.setPendingChange(PendingChange.UPDATE);
    }
  }

  @Override
  public void flush(
      final TargetIndex index, final WaitStateEntity entity, final BatchRequest batchRequest)
      throws PersistenceException {
    switch (Objects.requireNonNull(entity.getPendingChange())) {
      case CREATE -> batchRequest.add(index, entity);
      case UPDATE -> update(index, entity, batchRequest);
      case DELETE -> batchRequest.delete(index, entity.getId());
      default ->
          throw new IllegalStateException("Unexpected pending change " + entity.getPendingChange());
    }
  }

  @Override
  public String getIndexName() {
    return indexName;
  }

  @VisibleForTesting
  public WaitStateTransformer<R> getTransformer() {
    return transformer;
  }

  private void populate(final Record<R> record, final WaitStateEntity entity) {
    final var entry = transformer.transform(record);

    entity
        .setRootProcessInstanceKey(entry.getRootProcessInstanceKey())
        .setProcessInstanceKey(entry.getProcessInstanceKey())
        .setElementInstanceKey(entry.getElementInstanceKey())
        // the entity is shared within a batch, don't drop an elementId set by an earlier record
        .setElementId(entry.getElementId() != null ? entry.getElementId() : entity.getElementId())
        .setElementType(entry.getElementType() != null ? entry.getElementType().name() : null)
        .setWaitStateType(entry.getWaitStateType() != null ? entry.getWaitStateType().name() : null)
        .setBpmnProcessId(entry.getBpmnProcessId())
        .setDetails(serializeDetails(entry.getDetails()))
        .setTenantId(entry.getTenantId())
        .setPartitionId(entry.getPartitionId());
  }

  private void update(
      final TargetIndex index, final WaitStateEntity entity, final BatchRequest batchRequest) {
    final Map<String, Object> updateFields = new HashMap<>();
    // elementId is null when the record only carried the NO_CATCH_EVENT_FOUND sentinel; leave the
    // stored value untouched then. bpmnProcessId changes on cross-process migration.
    if (entity.getElementId() != null) {
      updateFields.put(WaitStateTemplate.ELEMENT_ID, entity.getElementId());
    }
    if (entity.getBpmnProcessId() != null) {
      updateFields.put(WaitStateTemplate.BPMN_PROCESS_ID, entity.getBpmnProcessId());
    }
    updateFields.put(WaitStateTemplate.DETAILS, entity.getDetails());
    if (entity.getElementId() == null) {
      batchRequest.update(index, entity.getId(), updateFields);
    } else {
      batchRequest.upsert(index, entity.getId(), entity, updateFields);
    }
  }

  private @Nullable String serializeDetails(final @Nullable WaitStateDetails details) {
    if (details == null) {
      return null;
    }
    try {
      return objectMapper.writeValueAsString(details);
    } catch (final JsonProcessingException e) {
      LOG.error("Failed to serialize wait state details: {}", e.getMessage(), e);
      return null;
    }
  }
}
