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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A data source that sends each connection request to its current connection pool, and takes a new
 * username and password by building a new pool next to it (see {@link SwappableClient}). The old
 * pool is closed once every connection taken from it has been closed, or after the drain timeout.
 */
@NullMarked
final class SwappableDataSource extends SwappableClient<HikariDataSource> implements DataSource {

  static final String USERNAME = "data.secondary-storage.rdbms.username";
  static final String PASSWORD = "data.secondary-storage.rdbms.password";

  /** Long enough for a query or an exporter flush that started on the old pool to finish. */
  private static final Duration DRAIN_TIMEOUT = Duration.ofMinutes(1);

  /** Added to the time the pool takes to open and validate a connection, before it gives up. */
  private static final Duration BUILD_MARGIN = Duration.ofSeconds(10);

  private final String poolName;
  private final @Nullable String username;
  private final @Nullable String password;
  private final Pools pools;
  private final AtomicInteger generation = new AtomicInteger(1);

  /**
   * @param name the name of the client in logs, such as {@code rdbms}
   * @param poolName the name of the first pool; each new pool adds a count to it, since the old one
   *     keeps its metrics until it closes
   * @param pools builds a pool from the rest of the tenant's configuration
   * @param connectionTimeout how long a pool waits for a connection
   * @param validationTimeout how long a pool waits for a connection to be validated
   */
  SwappableDataSource(
      final String name,
      final String poolName,
      final @Nullable String username,
      final @Nullable String password,
      final Pools pools,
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
  }

  @Override
  protected HikariDataSource build(final Map<String, String> values) {
    return pools.build(
        "%s-%d".formatted(poolName, generation.incrementAndGet()),
        values.getOrDefault(USERNAME, username),
        values.getOrDefault(PASSWORD, password));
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
  public Connection getConnection() throws SQLException {
    final var lease = openLease();
    try {
      return leased(lease.client().getConnection(), lease);
    } catch (final SQLException | RuntimeException e) {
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

  /** Returns this data source, or its current pool, or what the current pool wraps. */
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

  /** Returns the connection, which closes the lease once it's closed. */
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

  /**
   * Tells a database that rejected the credentials from one that couldn't be reached, by the SQL
   * state of the failure (class {@code 28} for invalid authorization, {@code 08} for a connection
   * exception) or a network failure behind it. SQL Server and Oracle report a failed login with
   * other SQL states, so their error codes are checked first.
   */
  @VisibleForTesting
  static Exception classify(final Exception failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof final SQLException sql && rejectedCredentials(sql)) {
        return ClientCheckException.authenticationFailed(
            "The database rejected the credentials", failure);
      }
    }
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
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

  private static boolean rejectedCredentials(final SQLException failure) {
    final var state = failure.getSQLState();
    final var message = failure.getMessage();
    return failure instanceof SQLInvalidAuthorizationSpecException
        || (state != null && state.startsWith("28"))
        // SQL Server: Login failed for user
        || failure.getErrorCode() == 18456
        // Oracle: ORA-01017: invalid username/password; logon denied
        || (message != null && message.contains("ORA-01017"));
  }

  /** Builds a pool with the given name, username and password. */
  @FunctionalInterface
  interface Pools {
    HikariDataSource build(String poolName, @Nullable String username, @Nullable String password);
  }
}
