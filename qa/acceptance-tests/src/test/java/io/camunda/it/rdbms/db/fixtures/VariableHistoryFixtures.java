/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.fixtures;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

import io.camunda.db.rdbms.write.RdbmsMapperBundle;
import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel;
import io.camunda.db.rdbms.write.domain.VariableHistoryDbModel.Builder;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.function.Function;
import javax.sql.DataSource;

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

  /** Saves 20 rows with unique keys through the registered writer, like the other fixtures. */
  public static void createAndSaveRandomVariableHistoryItems(
      final RdbmsWriters rdbmsWriters, final Function<Builder, Builder> builderFunction) {
    for (int i = 0; i < 20; i++) {
      rdbmsWriters
          .getVariableHistoryWriter()
          .create(createRandomVariableHistoryItem(builderFunction));
    }

    rdbmsWriters.flush();
  }

  /**
   * Returns the name of the variable history table, with the table prefix the mappers use. It is
   * for plain JDBC, as the variable history reader is a stub until its search lands.
   */
  public static String variableHistoryTable(final CamundaRdbmsTestApplication testApplication) {
    final Map<String, RdbmsMapperBundle> bundles = testApplication.bean("rdbmsMapperBundles");
    final var prefix =
        bundles
            .get(DEFAULT_PHYSICAL_TENANT_ID)
            .sqlSessionFactory()
            .getConfiguration()
            .getVariables()
            .getProperty("prefix", "");
    return prefix + "VARIABLE_HISTORY";
  }

  /** Counts the variable history rows whose column holds the key, with plain JDBC. */
  public static long countRows(
      final CamundaRdbmsTestApplication testApplication, final String column, final long key) {
    try (final var connection = testApplication.bean(DataSource.class).getConnection();
        final var statement =
            connection.prepareStatement(
                "SELECT COUNT(*) FROM "
                    + variableHistoryTable(testApplication)
                    + " WHERE "
                    + column
                    + " = ?")) {
      statement.setLong(1, key);
      try (final var resultSet = statement.executeQuery()) {
        resultSet.next();
        return resultSet.getLong(1);
      }
    } catch (final SQLException e) {
      throw new IllegalStateException("Failed to count the variable history rows", e);
    }
  }
}
