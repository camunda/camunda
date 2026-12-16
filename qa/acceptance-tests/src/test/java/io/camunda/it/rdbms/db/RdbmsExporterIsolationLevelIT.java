/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.zeebe.test.util.testcontainers.TestSearchContainers.createDefaultMariaDBContainer;
import static io.camunda.zeebe.test.util.testcontainers.TestSearchContainers.createDefaultMySQLContainer;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.application.commons.rdbms.RdbmsDataSources;
import io.camunda.configuration.data.secondarystorage.Rdbms;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;

/**
 * The exporter flush asks for READ COMMITTED so that history cleanup cannot gap-lock the inserts of
 * another partition's flush. MySQL and MariaDB default to REPEATABLE READ, the only databases where
 * leaving the level unset changes behavior, so the level the exporter's connections actually run at
 * is checked against real servers rather than inferred from the pool settings.
 */
@Tag("rdbms")
final class RdbmsExporterIsolationLevelIT {

  @Test
  void shouldRunExporterConnectionsAtReadCommittedOnMariaDb() throws Exception {
    try (final var database = createDefaultMariaDBContainer()) {
      database.start();
      assertExporterRunsAtReadCommitted(database);
    }
  }

  @Test
  void shouldRunExporterConnectionsAtReadCommittedOnMySql() throws Exception {
    try (final var database = createDefaultMySQLContainer()) {
      database.start();
      assertExporterRunsAtReadCommitted(database);
    }
  }

  private static void assertExporterRunsAtReadCommitted(final JdbcDatabaseContainer<?> database)
      throws Exception {
    // given
    final var rdbms = new Rdbms();
    rdbms.setUrl(database.getJdbcUrl());
    rdbms.setUsername(database.getUsername());
    rdbms.setPassword(database.getPassword());

    try (final var dataSources =
        RdbmsDataSources.of(Map.of(DEFAULT_PHYSICAL_TENANT_ID, rdbms), new SimpleMeterRegistry())) {

      // when
      final var exporterLevel =
          sessionIsolation(dataSources.exporterDataSourceFor(DEFAULT_PHYSICAL_TENANT_ID));
      final var readerLevel =
          sessionIsolation(dataSources.dataSourceFor(DEFAULT_PHYSICAL_TENANT_ID));

      // then
      assertThat(exporterLevel).isEqualTo("READ-COMMITTED");
      assertThat(readerLevel)
          .as("the pool used for reads keeps the server default")
          .isEqualTo("REPEATABLE-READ");
    }
  }

  private static String sessionIsolation(final DataSource dataSource) throws SQLException {
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement();
        final var result = statement.executeQuery("SELECT @@session.transaction_isolation")) {
      result.next();
      return result.getString(1);
    }
  }
}
