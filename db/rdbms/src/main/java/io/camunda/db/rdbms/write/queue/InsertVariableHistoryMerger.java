/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.queue;

import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import org.jspecify.annotations.NullMarked;

/**
 * Merges variable history inserts into one batch insert. The batch is keyed by the history item
 * key, not the variable key, so two changes of one variable both stay in the batch.
 */
@NullMarked
public class InsertVariableHistoryMerger extends BatchInsertMerger<VariableHistoryDbModel> {

  public InsertVariableHistoryMerger(
      final VariableHistoryDbModel variableHistory, final int maxBatchSize) {
    super(
        ContextType.VARIABLE_HISTORY,
        variableHistory,
        maxBatchSize,
        VariableHistoryDbModel::variableHistoryItemKey);
  }
}
