/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import static io.camunda.application.commons.rdbms.SwappableDataSource.PASSWORD;
import static io.camunda.application.commons.rdbms.SwappableDataSource.USERNAME;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.data.secondarystorage.Rdbms;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SwappableDataSourceTest {

  private static final String TENANT = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final Rdbms rdbms = new Rdbms();
  private RdbmsDataSources dataSources;

  @BeforeEach
  void setUp() throws Exception {
    rdbms.setUrl("jdbc:h2:mem:swappable-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
    rdbms.setUsername("sa");
    rdbms.setPassword("");
    dataSources = RdbmsDataSources.of(Map.of(TENANT, rdbms), meterRegistry);
    execute(dataSources.dataSourceFor(TENANT), "CREATE USER ALICE PASSWORD 'secret' ADMIN");
  }

  @AfterEach
  void tearDown() {
    dataSources.close();
  }

  @Test
  void shouldConnectWithTheNewCredentialsAfterARefresh() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));

    // when
    dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "secret"));

    // then
    assertThat(currentUser(dataSource)).isEqualTo("ALICE");
  }

  @Test
  void shouldTakeTheUsernameFromTheConfigurationWhenOnlyThePasswordChanges() throws Exception {
    // given
    execute(dataSources.dataSourceFor(TENANT), "ALTER USER SA SET PASSWORD 'rotated'");
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));

    // when
    dataSource.refresh(Map.of(PASSWORD, "rotated"));

    // then
    assertThat(currentUser(dataSource)).isEqualTo("SA");
    assertThat(dataSource.unwrap(HikariDataSource.class).getPassword()).isEqualTo("rotated");
  }

  @Test
  void shouldKeepTheCurrentPoolWhenTheDatabaseRejectsTheNewCredentials() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));
    final var current = dataSource.unwrap(HikariDataSource.class);

    // when
    assertThatThrownBy(() -> dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "wrong")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));

    // then
    assertThat(dataSource.unwrap(HikariDataSource.class)).isSameAs(current);
    assertThat(currentUser(dataSource)).isEqualTo("SA");
  }

  @Test
  void shouldReportADatabaseThatCannotBeReached() throws Exception {
    // given
    final var unreachable = new Rdbms();
    unreachable.setUrl("jdbc:postgresql://localhost:1/camunda");
    unreachable.setUsername("camunda");
    unreachable.setPassword("camunda");

    try (final var registry =
        RdbmsDataSources.of(Map.of(TENANT, unreachable), new SimpleMeterRegistry())) {
      final var dataSource = swappable(registry.dataSourceFor(TENANT));

      // when / then
      assertThatThrownBy(() -> dataSource.refresh(Map.of(PASSWORD, "rotated")))
          .isInstanceOfSatisfying(
              ClientRefreshException.class,
              e -> assertThat(e.outcome()).isEqualTo(Outcome.UNREACHABLE));
    }
  }

  @Test
  void shouldCloseTheOldPoolOnceItsConnectionsAreClosed() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));
    final var old = dataSource.unwrap(HikariDataSource.class);
    final var connection = dataSource.getConnection();

    // when
    dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "secret"));

    // then
    await()
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .until(() -> !old.isClosed());
    assertThat(connection.isValid(1)).isTrue();
    connection.close();
    await().until(old::isClosed);
  }

  @Test
  void shouldStartBothReplacementPoolsInTheTenantsThreadGroup() throws Exception {
    // given
    final var tenantId = UUID.randomUUID().toString();
    final var tenantThreads = new ThreadGroup("physical-tenant-" + tenantId);
    try (final var registry =
        RdbmsDataSources.of(
            Map.of(tenantId, rdbms),
            meterRegistry,
            null,
            physicalTenantId -> Optional.of(tenantThreads))) {
      final var query = swappable(registry.dataSourceFor(tenantId));
      final var exporter = swappable(registry.exporterDataSourceFor(tenantId));
      final var credentials = Map.of(USERNAME, "ALICE", PASSWORD, "secret");

      // when
      query.refresh(credentials);
      exporter.refresh(credentials);

      // then
      final var threads = Thread.getAllStackTraces().keySet();
      for (final var dataSource : List.of(query, exporter)) {
        final var poolName = dataSource.unwrap(HikariDataSource.class).getPoolName();
        assertThat(threads)
            .filteredOn(thread -> thread.getName().startsWith(poolName))
            .isNotEmpty()
            .allSatisfy(thread -> assertThat(thread.getThreadGroup()).isSameAs(tenantThreads));
      }
    }
  }

  @ParameterizedTest
  @MethodSource("rejectedLogins")
  void shouldTellAFailedLoginOfEachVendor(final SQLException failure) {
    // when
    final var classified = SwappableDataSource.classify(new SQLException("wrapped", failure));

    // then
    assertThat(classified)
        .isInstanceOfSatisfying(
            ClientCheckException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
  }

  static Stream<SQLException> rejectedLogins() {
    return Stream.of(
        new SQLException("password authentication failed for user", "28P01"),
        new SQLInvalidAuthorizationSpecException("Access denied for user"),
        new SQLException("Login failed for user 'camunda'.", "S0001", 18456),
        new SQLException("Login failed for user 'camunda'.", "08001", 18456),
        new SQLException("ORA-01017: invalid username/password; logon denied", "72000", 1017),
        new SQLException("invalid credential or not authorized", "72000", 1017),
        new SQLException("the account is locked", "72000", 28000),
        new SQLException(
            "Login failed. The password of the account must be changed.", "S0001", 18488));
  }

  @Test
  void shouldKeepTheExporterPoolAtReadCommittedAfterARefresh() throws Exception {
    // given
    final var dataSource = swappable(dataSources.exporterDataSourceFor(TENANT));

    // when
    dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "secret"));

    // then
    final var pool = dataSource.unwrap(HikariDataSource.class);
    assertThat(pool.getPoolName()).isEqualTo("camunda-rdbms-exporter-default-2");
    assertThat(pool.getTransactionIsolation()).isEqualTo("TRANSACTION_READ_COMMITTED");
    assertThat(currentUser(dataSource)).isEqualTo("ALICE");
  }

  @Test
  void shouldKeepTheNameOfThePoolMetricsAfterARefresh() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));
    final var old = dataSource.unwrap(HikariDataSource.class);

    // when
    dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "secret"));
    currentUser(dataSource);
    await().until(old::isClosed);

    // then
    assertThat(meterRegistry.getMeters())
        .extracting(Meter::getId)
        .filteredOn(id -> id.getName().startsWith("hikaricp."))
        .extracting(id -> id.getTag("pool"))
        .isNotEmpty()
        .isSubsetOf("camunda-rdbms-default", "camunda-rdbms-exporter-default");
    assertThat(maxConnections("camunda-rdbms-default")).isEqualTo(maximumPoolSize());
  }

  @Test
  void shouldAddUpTheConnectionsOfBothPoolsWhileTheOldOneDrains() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));
    final var connection = dataSource.getConnection();

    // when
    dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "secret"));

    // then
    assertThat(maxConnections("camunda-rdbms-default")).isEqualTo(2 * maximumPoolSize());
    connection.close();
    await()
        .untilAsserted(
            () -> assertThat(maxConnections("camunda-rdbms-default")).isEqualTo(maximumPoolSize()));
  }

  @Test
  void shouldNotCountAPoolThatFailedItsCheck() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));

    // when
    assertThatThrownBy(() -> dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "wrong")))
        .isInstanceOf(ClientRefreshException.class);

    // then
    await()
        .untilAsserted(
            () -> assertThat(maxConnections("camunda-rdbms-default")).isEqualTo(maximumPoolSize()));
  }

  @Test
  void shouldRemoveThePoolMetricsOnceClosed() throws Exception {
    // given
    final var dataSource = swappable(dataSources.dataSourceFor(TENANT));
    dataSource.refresh(Map.of(USERNAME, "ALICE", PASSWORD, "secret"));
    currentUser(dataSource);

    // when
    dataSources.close();

    // then
    assertThat(meterRegistry.getMeters())
        .extracting(Meter::getId)
        .extracting(Meter.Id::getName)
        .noneMatch(name -> name.startsWith("hikaricp."));
  }

  @Test
  void shouldCloseANewPoolThatIsStillStartingWhenClosed() throws Exception {
    // given
    final var poolName = "swappable-" + UUID.randomUUID();
    final var connecting = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var dataSource =
        new SwappableDataSource(
            "rdbms",
            poolName,
            "sa",
            "",
            (name, username, password) -> {
              final var pool = new HikariDataSource();
              pool.setPoolName(name);
              pool.setMaximumPoolSize(1);
              pool.setDataSource(
                  name.equals(poolName)
                      ? h2(rdbms.getUrl())
                      : connectingUntil(rdbms.getUrl(), connecting, release));
              return pool;
            },
            new SwappablePoolMetrics(poolName, new SimpleMeterRegistry()),
            Duration.ofSeconds(30),
            Duration.ofSeconds(5),
            Thread.ofPlatform().daemon().factory());
    final var refresh =
        CompletableFuture.runAsync(() -> dataSource.refresh(Map.of(PASSWORD, "rotated")));
    connecting.await();

    // when
    dataSource.close();
    release.countDown();

    // then
    assertThatThrownBy(refresh::join).hasCauseInstanceOf(ClientRefreshException.class);
    await()
        .untilAsserted(
            () ->
                assertThat(Thread.getAllStackTraces().keySet())
                    .extracting(Thread::getName)
                    .noneMatch(thread -> thread.startsWith(poolName + "-2")));
  }

  @Test
  void shouldFailToConnectOnceClosed() {
    // given
    final var dataSource = dataSources.dataSourceFor(TENANT);

    // when
    dataSources.close();

    // then
    assertThatThrownBy(dataSource::getConnection).isInstanceOf(SQLException.class);
  }

  private static DataSource h2(final String url) {
    return connectingUntil(url, new CountDownLatch(0), new CountDownLatch(0));
  }

  /** A data source whose connections wait for the latch, without stopping when interrupted. */
  private static DataSource connectingUntil(
      final String url, final CountDownLatch connecting, final CountDownLatch release) {
    return (DataSource)
        Proxy.newProxyInstance(
            SwappableDataSourceTest.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              if (method.getName().equals("getConnection")) {
                connecting.countDown();
                boolean released = false;
                while (!released) {
                  try {
                    released = release.await(1, TimeUnit.SECONDS);
                  } catch (final InterruptedException ignored) {
                    // like a driver that doesn't stop a connect when interrupted
                  }
                }
                return DriverManager.getConnection(url, "sa", "");
              }
              final var type = method.getReturnType();
              return type == int.class ? 0 : type == boolean.class ? false : null;
            });
  }

  private double maxConnections(final String pool) {
    return meterRegistry.get("hikaricp.connections.max").tag("pool", pool).gauge().value();
  }

  private int maximumPoolSize() {
    return rdbms.getConnectionPool().getMaximumPoolSize();
  }

  private static SwappableDataSource swappable(final DataSource dataSource) throws SQLException {
    return dataSource.unwrap(SwappableDataSource.class);
  }

  private static String currentUser(final DataSource dataSource) throws SQLException {
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement();
        final var result = statement.executeQuery("SELECT CURRENT_USER")) {
      result.next();
      return result.getString(1);
    }
  }

  private static void execute(final DataSource dataSource, final String sql) throws SQLException {
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement()) {
      statement.execute(sql);
      connection.commit();
    }
  }
}
