/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.service;

import io.camunda.db.rdbms.config.VendorDatabaseProperties;
import io.camunda.db.rdbms.sql.VariableHistoryMapper;
import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.queue.BatchInsertDto;
import io.camunda.db.rdbms.write.queue.ContextType;
import io.camunda.db.rdbms.write.queue.ExecutionQueue;
import io.camunda.db.rdbms.write.queue.InsertVariableHistoryMerger;
import io.camunda.db.rdbms.write.queue.QueueItem;
import io.camunda.db.rdbms.write.queue.WriteStatementType;
import org.jspecify.annotations.NullMarked;

/**
 * Queues one insert per variable history entry and merges it into the pending batch insert. The
 * value is cut to the limits of the database vendor first.
 */
@NullMarked
public class VariableHistoryWriter extends ProcessInstanceDependant implements RdbmsWriter {

  private final ExecutionQueue executionQueue;
  private final VendorDatabaseProperties vendorDatabaseProperties;
  private final RdbmsWriterConfig config;

  public VariableHistoryWriter(
      final ExecutionQueue executionQueue,
      final VariableHistoryMapper mapper,
      final VendorDatabaseProperties vendorDatabaseProperties,
      final RdbmsWriterConfig config) {
    super(mapper);
    this.executionQueue = executionQueue;
    this.vendorDatabaseProperties = vendorDatabaseProperties;
    this.config = config;
  }

  public void create(final VariableHistoryDbModel variableHistory) {
    final var truncatedEntry =
        variableHistory.truncateValue(
            vendorDatabaseProperties.variableValuePreviewSize(),
            vendorDatabaseProperties.charColumnMaxBytes());

    // On SQL Server the audit log insert binds more parameters per row (39, history: 22), so a
    // batch size that is safe for the audit log is safe here too.
    final var wasMerged =
        executionQueue.tryMergeWithExistingQueueItem(
            new InsertVariableHistoryMerger(
                truncatedEntry, config.insertBatchingConfig().auditLogInsertBatchSize()));

    if (!wasMerged) {
      executionQueue.executeInQueue(
          new QueueItem(
              ContextType.VARIABLE_HISTORY,
              WriteStatementType.INSERT,
              truncatedEntry.variableHistoryItemKey(),
              "io.camunda.db.rdbms.sql.VariableHistoryMapper.insert",
              new BatchInsertDto<>(truncatedEntry)));
    }
  }
}
