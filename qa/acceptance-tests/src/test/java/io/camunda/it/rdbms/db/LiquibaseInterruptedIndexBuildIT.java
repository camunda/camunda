/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.it.rdbms.db.util.RdbmsTestConfiguration;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.JdbcDatabaseContainer;

/**
 * PostgreSQL and Oracle keep an unfinished index when an online index build is interrupted, for
 * example because the database session is killed. The next start must replace it instead of taking
 * it for the finished index.
 */
@Tag("rdbms")
class LiquibaseInterruptedIndexBuildIT {

  private static final String INDEX_NAME = "IDX_AUDIT_LOG_TYPE_TIMESTAMP";
  private static final String INDEXED_COLUMNS = "audit_log (partition_id, entity_type, timestamp)";
  private static final String CHANGE_SET_ID = "create_audit_log_entity_type_timestamp_index";

  private static final String POSTGRES_COUNT_INDEXES =
      "SELECT COUNT(*) FROM pg_index WHERE indexrelid = to_regclass('" + INDEX_NAME + "')";
  private static final String POSTGRES_COUNT_UNFINISHED =
      POSTGRES_COUNT_INDEXES + " AND NOT indisvalid";
  private static final String ORACLE_COUNT_INDEXES =
      "SELECT COUNT(*) FROM user_indexes WHERE index_name = '" + INDEX_NAME + "'";
  // the build keeps concurrent changes in this table until it is finished
  private static final String ORACLE_COUNT_UNFINISHED =
      "SELECT COUNT(*) FROM user_objects i JOIN user_objects j"
          + " ON j.object_name = 'SYS_JOURNAL_' || i.object_id"
          + " WHERE i.object_name = '"
          + INDEX_NAME
          + "'";

  private JdbcDatabaseContainer<?> database;
  private CamundaRdbmsTestApplication app;

  @AfterEach
  void tearDown() {
    if (app != null) {
      app.close();
    }
  }

  @Test
  void shouldRebuildIndexLeftUnfinishedOnPostgres() throws Exception {
    // given
    startAndStopApplicationWith(TestSearchContainers.createDefaultPostgresContainer());
    interruptPostgresIndexBuild();
    assertThat(count(POSTGRES_COUNT_UNFINISHED)).isOne();

    // when
    app.start();

    // then
    assertThat(count(POSTGRES_COUNT_INDEXES)).isOne();
    assertThat(count(POSTGRES_COUNT_UNFINISHED)).isZero();
  }

  @Test
  void shouldRebuildIndexLeftUnfinishedOnOracle() throws Exception {
    // given
    startAndStopApplicationWith(TestSearchContainers.createDefaultOracleContainer());
    interruptOracleIndexBuild();
    assertThat(count(ORACLE_COUNT_UNFINISHED)).isOne();

    // when
    app.start();

    // then
    assertThat(count(ORACLE_COUNT_INDEXES)).isOne();
    assertThat(count(ORACLE_COUNT_UNFINISHED)).isZero();
  }

  /** Another node may still be building the index when its migration lock has expired. */
  @Test
  void shouldNotInterruptRunningIndexBuildOnPostgres() throws Exception {
    // given
    startAndStopApplicationWith(TestSearchContainers.createDefaultPostgresContainer());
    forgetIndex();
    try (final var writer = connect();
        final var builder = connect()) {
      insertWithoutCommit(writer);
      final var build =
          executeAsync(
              builder, "CREATE INDEX CONCURRENTLY " + INDEX_NAME + " ON " + INDEXED_COLUMNS);
      Awaitility.await("until the index build has started")
          .until(() -> count(POSTGRES_COUNT_UNFINISHED) == 1);

      // when
      final var start = CompletableFuture.runAsync(app::start);

      // then
      assertThat(start).succeedsWithin(Duration.ofMinutes(2));
      writer.rollback();
      assertThat(build).succeedsWithin(Duration.ofSeconds(30));
      assertThat(count(POSTGRES_COUNT_INDEXES)).isOne();
      assertThat(count(POSTGRES_COUNT_UNFINISHED)).isZero();
    }
  }

  private void startAndStopApplicationWith(final JdbcDatabaseContainer<?> container) {
    database = container;
    app =
        new CamundaRdbmsTestApplication(RdbmsTestConfiguration.class)
            .withRdbms()
            .withDatabaseContainer(container);
    app.start();
    app.stop();
  }

  private void interruptPostgresIndexBuild() throws SQLException {
    forgetIndex();
    try (final var writer = connect();
        final var builder = connect();
        final var builderStatement = builder.createStatement()) {
      insertWithoutCommit(writer);
      builderStatement.execute("SET statement_timeout = '1s'");
      assertThatThrownBy(
              () ->
                  builderStatement.execute(
                      "CREATE INDEX CONCURRENTLY " + INDEX_NAME + " ON " + INDEXED_COLUMNS))
          .hasMessageContaining("statement timeout");
    }
  }

  /** Oracle cleans up after a cancelled statement, so the session has to be killed. */
  private void interruptOracleIndexBuild() throws SQLException {
    forgetIndex();
    try (final var writer = connect();
        final var builder = connect();
        final var admin =
            DriverManager.getConnection(
                database.getJdbcUrl(), "system", TestSearchContainers.CAMUNDA_PASSWORD);
        final var adminStatement = admin.createStatement()) {
      final var sessionId = queryString(builder, "SELECT SYS_CONTEXT('USERENV', 'SID') FROM dual");
      final var session =
          queryString(
              admin,
              "SELECT sid || ',' || serial# FROM v$session WHERE sid = " + Long.valueOf(sessionId));
      insertWithoutCommit(writer);

      final var build =
          executeAsync(
              builder, "CREATE INDEX " + INDEX_NAME + " ON " + INDEXED_COLUMNS + " ONLINE");
      Awaitility.await("until the index build has started")
          .until(() -> count(ORACLE_COUNT_UNFINISHED) == 1);

      try {
        adminStatement.execute("ALTER SYSTEM KILL SESSION '" + session + "' IMMEDIATE");
      } catch (final SQLException e) {
        // ORA-00031: the session is busy and ends as soon as it can
        assertThat(e.getErrorCode()).isEqualTo(31);
      }
      assertThat(build).failsWithin(Duration.ofSeconds(30));
    }
  }

  private static CompletableFuture<Void> executeAsync(
      final Connection connection, final String sql) {
    return CompletableFuture.runAsync(
        () -> {
          try (final var statement = connection.createStatement()) {
            statement.execute(sql);
          } catch (final SQLException e) {
            throw new IllegalStateException(e);
          }
        });
  }

  /** Puts the schema in the state before the changeset ran. */
  private void forgetIndex() throws SQLException {
    try (final var connection = connect();
        final var statement = connection.createStatement()) {
      statement.execute("DROP INDEX " + INDEX_NAME);
      assertThat(
              statement.executeUpdate(
                  "DELETE FROM databasechangelog WHERE id = '" + CHANGE_SET_ID + "'"))
          .isOne();
    }
  }

  /** An online index build waits for this transaction before it finishes. */
  private static void insertWithoutCommit(final Connection connection) throws SQLException {
    connection.setAutoCommit(false);
    try (final var statement = connection.createStatement()) {
      statement.execute(
          "INSERT INTO audit_log (audit_log_key, timestamp) VALUES ('open', CURRENT_TIMESTAMP)");
    }
  }

  private int count(final String sql) throws SQLException {
    try (final var connection = connect()) {
      return Integer.parseInt(queryString(connection, sql));
    }
  }

  private static String queryString(final Connection connection, final String sql)
      throws SQLException {
    try (final var statement = connection.createStatement();
        final var result = statement.executeQuery(sql)) {
      result.next();
      return result.getString(1);
    }
  }

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(
        database.getJdbcUrl(), database.getUsername(), database.getPassword());
  }
}
