/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.index;

import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.entities.HistoryDeletionEntity;
import io.camunda.zeebe.protocol.record.value.HistoryDeletionRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import org.jspecify.annotations.NullMarked;

@NullMarked
public class TargetIndexLocator {

  public TargetIndex locateOrdinalIndex(
      final IndexTemplateDescriptor template, final int storageOrdinal) {
    return targetIndexForOrdinal(template.getFullQualifiedName(), storageOrdinal);
  }

  public TargetIndex locateOrdinalIndex(
      final String indexName, final StorageOrdinalRelated ordinalRelated) {
    final var ordinal = ordinalRelated.getStorageOrdinal();
    return targetIndexForOrdinal(indexName, ordinal);
  }

  public TargetIndex locateHistoryDeletionOrdinalIndex(
      final String indexName, final HistoryDeletionRecordValue historyDeletionRecordValue) {
    final var ordinal = historyDeletionRecordValue.getResourceStorageOrdinal();
    return targetIndexForOrdinal(indexName, ordinal);
  }

  /**
   * Locates the index holding the resource of the given history deletion entity. Entities written
   * before the resource storage ordinal was introduced have none, and live in the main index.
   */
  public TargetIndex locateHistoryDeletionOrdinalIndex(
      final String indexName, final HistoryDeletionEntity historyDeletionEntity) {
    final var ordinal = historyDeletionEntity.getResourceStorageOrdinal();
    if (ordinal == null) {
      return TargetIndex.mainIndex(indexName);
    }
    return targetIndexForOrdinal(indexName, ordinal);
  }

  public TargetIndex locateMainIndex(final String indexName) {
    return TargetIndex.mainIndex(indexName);
  }

  private TargetIndex targetIndexForOrdinal(final String indexName, final int ordinal) {
    if (ordinal <= OrdinalIndex.DEFAULT_ORDINAL) {
      return TargetIndex.mainIndex(indexName);
    }
    return TargetIndex.ordinalIndex(indexName, ordinal);
  }
}
