/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import static io.camunda.application.commons.rdbms.SwappableDataSource.PASSWORD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

/** Moves a data source to a new password against a real PostgreSQL. */
class SwappableDataSourceIT {

  private static final PostgreSQLContainer<?> POSTGRES =
      TestSearchContainers.createDefaultPostgresContainer();

  private final String username = "rotating_" + UUID.randomUUID().toString().replace("-", "");
  private SwappableDataSource dataSource;

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @BeforeEach
  void setUp() throws SQLException {
    admin("CREATE ROLE %s LOGIN PASSWORD 'old'".formatted(username));
    final var poolName = "swappable-" + UUID.randomUUID();
    dataSource =
        new SwappableDataSource(
            "rdbms",
            poolName,
            username,
            "old",
            (name, user, password) -> {
              final var pool = new HikariDataSource();
              pool.setPoolName(name);
              pool.setJdbcUrl(POSTGRES.getJdbcUrl());
              pool.setUsername(user);
              pool.setPassword(password);
              pool.setMaximumPoolSize(2);
              return pool;
            },
            new SwappablePoolMetrics(poolName, new SimpleMeterRegistry()),
            Duration.ofSeconds(10),
            Duration.ofSeconds(5),
            Thread.ofPlatform().daemon().factory());
  }

  @AfterEach
  void tearDown() throws SQLException {
    dataSource.close();
    admin("DROP ROLE %s".formatted(username));
  }

  @Test
  void shouldConnectWithTheNewPasswordOnceTheDatabaseAcceptsIt() throws SQLException {
    // given
    assertThat(currentUser(dataSource)).isEqualTo(username);
    admin("ALTER ROLE %s PASSWORD 'new'".formatted(username));

    // when
    dataSource.refresh(Map.of(PASSWORD, "new"));

    // then
    assertThat(currentUser(dataSource)).isEqualTo(username);
  }

  @Test
  void shouldTellAPasswordThatTheDatabaseRejects() throws SQLException {
    // given
    assertThat(currentUser(dataSource)).isEqualTo(username);

    // when / then
    assertThatThrownBy(() -> dataSource.refresh(Map.of(PASSWORD, "wrong")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
    assertThat(currentUser(dataSource)).isEqualTo(username);
  }

  private static String currentUser(final DataSource dataSource) throws SQLException {
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement();
        final var result = statement.executeQuery("SELECT current_user")) {
      result.next();
      return result.getString(1);
    }
  }

  private static void admin(final String sql) throws SQLException {
    try (final var connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        final var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }
}
