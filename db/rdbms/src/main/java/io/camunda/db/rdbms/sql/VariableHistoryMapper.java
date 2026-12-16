/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.sql;

import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.queue.BatchInsertDto;
import org.jspecify.annotations.NullMarked;

/**
 * Writes and deletes the rows of the {@code VARIABLE_HISTORY} table. The reads are added together
 * with the search and get endpoints of the variable history.
 */
@NullMarked
public interface VariableHistoryMapper extends ProcessInstanceDependantMapper {

  /**
   * Inserts all rows in one statement. SQL Server binds at most 2100 parameters per statement, so a
   * batch holds at most 95 rows there (22 columns each).
   */
  void insert(BatchInsertDto<VariableHistoryDbModel> dto);
}
