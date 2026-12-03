/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.handlers;

import static io.camunda.exporter.utils.ExporterUtil.toOffsetDateTime;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.camunda.exporter.exceptions.PersistenceException;
import io.camunda.exporter.index.TargetIndex;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.webapps.schema.entities.StorageOrdinalEntity;
import io.camunda.webapps.schema.entities.StorageOrdinalState;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Creates the lifecycle document of a storage ordinal the first time this exporter sees a process
 * instance record that carries it.
 *
 * <p><strong>Temporary.</strong> This stands in until the engine writes its "active ordinal"
 * record, which will replace this trigger; from then on only partition 1's exporter writes the
 * lifecycle document. Until then every partition's exporter writes, which is safe because the write
 * only creates a missing document and never changes an existing one. {@code activeAt} is the
 * timestamp of the first record that the winning partition exported, so it can differ after a
 * restore from backup.
 */
public class StorageOrdinalHandler
    implements MainIndexExporterHandler<StorageOrdinalEntity, ProcessInstanceRecordValue> {

  // Live ordinals are expected to number in the tens (rollover period x retention), so this only
  // bounds memory; an evicted ordinal costs one extra upsert that changes nothing.
  private static final int KNOWN_ORDINALS_MAX_SIZE = 100;

  private final Cache<Integer, Boolean> knownOrdinals =
      Caffeine.newBuilder().maximumSize(KNOWN_ORDINALS_MAX_SIZE).executor(Runnable::run).build();

  private final String indexName;

  public StorageOrdinalHandler(final String indexName) {
    this.indexName = indexName;
  }

  @Override
  public ValueType getHandledValueType() {
    return ValueType.PROCESS_INSTANCE;
  }

  @Override
  public Class<StorageOrdinalEntity> getEntityType() {
    return StorageOrdinalEntity.class;
  }

  @Override
  public boolean handlesRecord(final Record<ProcessInstanceRecordValue> record) {
    final int storageOrdinal = record.getValue().getStorageOrdinal();
    return storageOrdinal > StorageOrdinalRelated.MAIN_INDEX
        && knownOrdinals.getIfPresent(storageOrdinal) == null;
  }

  @Override
  public List<String> generateIds(final Record<ProcessInstanceRecordValue> record) {
    return List.of(String.valueOf(record.getValue().getStorageOrdinal()));
  }

  @Override
  public StorageOrdinalEntity createNewEntity(final String id) {
    return new StorageOrdinalEntity().setId(id);
  }

  @Override
  public void updateEntity(
      final Record<ProcessInstanceRecordValue> record, final StorageOrdinalEntity entity) {
    final int storageOrdinal = record.getValue().getStorageOrdinal();
    knownOrdinals.put(storageOrdinal, Boolean.TRUE);

    entity.setStorageOrdinal(storageOrdinal).setState(StorageOrdinalState.ACTIVE);
    if (entity.getActiveAt() == null) {
      entity.setActiveAt(toOffsetDateTime(Instant.ofEpochMilli(record.getTimestamp())));
    }
  }

  @Override
  public void flush(
      final TargetIndex index, final StorageOrdinalEntity entity, final BatchRequest batchRequest)
      throws PersistenceException {
    // no update fields: creates the document if it is missing and leaves an existing one as is
    batchRequest.upsert(index, entity.getId(), entity, Map.of());
  }

  @Override
  public String getIndexName() {
    return indexName;
  }
}
