/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A node of the previous minor and a node of the next minor record their versions at the same time,
 * as during a rolling rollback: the newer version must survive.
 */
class RdbmsSchemaVersionStoreOverlappingRecordH2Test {

  private JdbcDataSource dataSource;

  @BeforeEach
  void setUp() throws Exception {
    dataSource = new JdbcDataSource();
    dataSource.setURL("jdbc:h2:mem:overlapping-record-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    execute(
        "CREATE TABLE RDBMS_SCHEMA_VERSION ("
            + "ID SMALLINT DEFAULT 1 NOT NULL PRIMARY KEY, VERSION VARCHAR(32) NOT NULL)");
  }

  @Test
  void shouldKeepNewerVersionRecordedBetweenReadAndUpdate() throws Exception {
    // given
    execute("INSERT INTO RDBMS_SCHEMA_VERSION (ID, VERSION) VALUES (1, '8.11.0')");

    // when: the next minor records its version after the previous minor has read 8.11.0
    olderStoreInterruptedByNewer().recordCurrentVersion();

    // then
    assertThat(readSchemaVersion()).isEqualTo("8.12.0");
  }

  @Test
  void shouldKeepNewerVersionRecordedBetweenReadAndInsert() throws Exception {
    // when: the next minor records its version after the previous minor has read no version
    olderStoreInterruptedByNewer().recordCurrentVersion();

    // then
    assertThat(readSchemaVersion()).isEqualTo("8.12.0");
  }

  private RdbmsSchemaVersionStore olderStoreInterruptedByNewer() {
    final var newerStore = new RdbmsSchemaVersionStore(dataSource, "", "8.12.0");
    return new RdbmsSchemaVersionStore(dataSource, "", "8.11.0") {
      private boolean interrupted;

      @Override
      protected String readSchemaVersion(final Connection connection, final String prefix)
          throws SQLException {
        final var version = super.readSchemaVersion(connection, prefix);
        if (!interrupted) {
          interrupted = true;
          newerStore.recordCurrentVersion();
        }
        return version;
      }
    };
  }

  private void execute(final String sql) throws Exception {
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private String readSchemaVersion() throws Exception {
    try (final var connection = dataSource.getConnection();
        final var resultSet =
            connection.createStatement().executeQuery("SELECT VERSION FROM RDBMS_SCHEMA_VERSION")) {
      return resultSet.next() ? resultSet.getString(1) : null;
    }
  }
}
