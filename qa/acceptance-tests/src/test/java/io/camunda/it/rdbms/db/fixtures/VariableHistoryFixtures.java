/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.fixtures;

import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel.Builder;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import java.time.OffsetDateTime;
import java.util.function.Function;

public final class VariableHistoryFixtures extends CommonFixtures {

  private VariableHistoryFixtures() {}

  /** Builds a model with unique keys and only the required fields set. */
  public static VariableHistoryDbModel createRandomVariableHistoryItem(
      final Function<Builder, Builder> builderFunction) {
    final var processInstanceKey = nextKey();
    final var builder =
        new Builder()
            .variableHistoryItemKey(nextKey())
            .variableKey(nextKey())
            .name("name-" + nextStringKey())
            .value("value-" + nextStringKey())
            .scopeKey(processInstanceKey)
            .processInstanceKey(processInstanceKey)
            .processDefinitionKey(nextKey())
            .processDefinitionId("process-" + nextStringKey())
            .tenantId("<default>")
            .timestamp(OffsetDateTime.now())
            .operationType(VariableHistoryItemOperationType.CREATE)
            .variableOperationType(VariableHistoryItemVariableOperationType.API)
            .actorType(VariableHistoryItemActorType.USER);
    return builderFunction.apply(builder).build();
  }
}
