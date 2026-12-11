/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import com.zaxxer.hikari.HikariDataSource;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.secretstore.refresh.SwappableClient;
import io.camunda.zeebe.util.VisibleForTesting;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

/**
 * Rotates credentials by replacing the connection pool. The old pool stays open until all borrowed
 * connections are returned or the drain timeout expires.
 */
@NullMarked
final class SwappableDataSource extends SwappableClient<HikariDataSource> implements DataSource {

  static final String USERNAME = "data.secondary-storage.rdbms.username";
  static final String PASSWORD = "data.secondary-storage.rdbms.password";

  private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(SwappableDataSource.class);

  /** Long enough for a schema migration that holds a connection on the old pool to finish. */
  private static final Duration DRAIN_TIMEOUT = Duration.ofMinutes(10);

  /** SQL Server and Oracle report some authentication failures outside SQL state class 28. */
  private static final Set<Integer> REJECTED_LOGIN_ERROR_CODES =
      Set.of(18456, 18486, 18487, 18488, 1017, 28000, 28001);

  /** Extra time, on top of the connection and validation timeouts, to build and check a pool. */
  private static final Duration BUILD_MARGIN = Duration.ofSeconds(10);

  private final String poolName;
  private final @Nullable String username;
  private final @Nullable String password;
  private final Pools pools;
  private final AutoCloseable metrics;
  private final AtomicInteger generation = new AtomicInteger(1);

  SwappableDataSource(
      final String name,
      final String poolName,
      final @Nullable String username,
      final @Nullable String password,
      final Pools pools,
      final AutoCloseable metrics,
      final Duration connectionTimeout,
      final Duration validationTimeout,
      final ThreadFactory threads) {
    super(
        name,
        Set.of(USERNAME, PASSWORD),
        pools.build(poolName, username, password),
        connectionTimeout.plus(validationTimeout).plus(BUILD_MARGIN),
        DRAIN_TIMEOUT,
        threads);
    this.poolName = poolName;
    this.username = username;
    this.password = password;
    this.pools = pools;
    this.metrics = metrics;
  }

  /** Start the pool eagerly so we can close it if the refresh times out during startup. */
  @Override
  protected HikariDataSource build(final Map<String, String> values) throws Exception {
    final var config =
        pools.build(
            "%s-%d".formatted(poolName, generation.incrementAndGet()),
            values.getOrDefault(USERNAME, username),
            values.getOrDefault(PASSWORD, password));
    try {
      return new HikariDataSource(config);
    } catch (final RuntimeException e) {
      throw classify(e);
    }
  }

  @Override
  protected void check(final HikariDataSource pool) throws Exception {
    try (final var connection = pool.getConnection()) {
      final var timeout = Math.toIntExact(Math.max(1, pool.getValidationTimeout() / 1000));
      if (!connection.isValid(timeout)) {
        throw new SQLException("A new connection to the database isn't valid");
      }
    } catch (final SQLException | RuntimeException e) {
      throw classify(e);
    }
  }

  @Override
  public void close() {
    try {
      super.close();
    } finally {
      try {
        metrics.close();
      } catch (final Exception e) {
        LOG.debug("Failed to remove the metrics of the {} pools", name(), e);
      }
    }
  }

  @Override
  public Connection getConnection() throws SQLException {
    final var lease = openLease();
    try {
      return leased(lease.client().getConnection(), lease);
    } catch (final Throwable e) {
      lease.close();
      throw e;
    }
  }

  @Override
  public Connection getConnection(final String username, final String password)
      throws SQLException {
    throw new SQLFeatureNotSupportedException();
  }

  @Override
  public @Nullable PrintWriter getLogWriter() throws SQLException {
    try (final var lease = openLease()) {
      return lease.client().getLogWriter();
    }
  }

  @Override
  public void setLogWriter(final PrintWriter out) throws SQLException {
    throw new SQLFeatureNotSupportedException();
  }

  @Override
  public int getLoginTimeout() throws SQLException {
    try (final var lease = openLease()) {
      return lease.client().getLoginTimeout();
    }
  }

  @Override
  public void setLoginTimeout(final int seconds) throws SQLException {
    throw new SQLFeatureNotSupportedException();
  }

  @Override
  public Logger getParentLogger() throws SQLFeatureNotSupportedException {
    throw new SQLFeatureNotSupportedException();
  }

  @Override
  public <T> T unwrap(final Class<T> type) throws SQLException {
    if (type.isInstance(this)) {
      return type.cast(this);
    }
    try (final var lease = openLease()) {
      return lease.client().unwrap(type);
    }
  }

  @Override
  public boolean isWrapperFor(final Class<?> type) throws SQLException {
    if (type.isInstance(this)) {
      return true;
    }
    try (final var lease = openLease()) {
      return lease.client().isWrapperFor(type);
    }
  }

  private Lease<HikariDataSource> openLease() throws SQLException {
    try {
      return lease();
    } catch (final IllegalStateException e) {
      throw new SQLException(e.getMessage(), e);
    }
  }

  /** Wraps the connection so that closing it also closes the lease. */
  private static Connection leased(
      final Connection connection, final Lease<HikariDataSource> lease) {
    return (Connection)
        Proxy.newProxyInstance(
            SwappableDataSource.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "equals" -> proxy == args[0];
                  case "hashCode" -> System.identityHashCode(proxy);
                  case "close" -> {
                    try {
                      connection.close();
                    } finally {
                      lease.close();
                    }
                    yield null;
                  }
                  default -> {
                    try {
                      yield method.invoke(connection, args);
                    } catch (final InvocationTargetException e) {
                      throw e.getCause();
                    }
                  }
                });
  }

  /** Check for authentication failures first: a connection error can wrap a rejected login. */
  @VisibleForTesting
  static Exception classify(final Exception failure) {
    for (final var cause : causes(failure)) {
      if (cause instanceof final SQLException sql && rejectedCredentials(sql)) {
        return ClientCheckException.authenticationFailed(
            "The database rejected the credentials", failure);
      }
    }
    for (final var cause : causes(failure)) {
      if (cause instanceof final SQLException sql && sql.getSQLState() != null) {
        if (sql.getSQLState().startsWith("08")) {
          return ClientCheckException.unreachable("The database couldn't be reached", failure);
        }
      }
      if (cause instanceof SocketException
          || cause instanceof SocketTimeoutException
          || cause instanceof UnknownHostException) {
        return ClientCheckException.unreachable("The database couldn't be reached", failure);
      }
    }
    return failure;
  }

  /** Walks the cause chain, guarding against cycles. */
  private static List<Throwable> causes(final Throwable failure) {
    final List<Throwable> causes = new ArrayList<>();
    final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
      causes.add(cause);
    }
    return causes;
  }

  private static boolean rejectedCredentials(final SQLException failure) {
    final var state = failure.getSQLState();
    final var message = failure.getMessage();
    return failure instanceof SQLInvalidAuthorizationSpecException
        || (state != null && state.startsWith("28"))
        || REJECTED_LOGIN_ERROR_CODES.contains(failure.getErrorCode())
        || (message != null && message.contains("ORA-01017"));
  }

  @FunctionalInterface
  interface Pools {
    HikariDataSource build(String poolName, @Nullable String username, @Nullable String password);
  }
}
