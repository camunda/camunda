/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.MetricsTrackerFactory;
import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.data.secondarystorage.Rdbms;
import io.camunda.configuration.data.secondarystorage.rdbms.RdbmsConnectionPool;
import io.camunda.db.rdbms.config.VendorDatabaseProperties;
import io.camunda.db.rdbms.config.VendorDatabasePropertiesLoader;
import io.camunda.secretstore.refresh.RefreshableClient;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.DatabaseDriver;

/**
 * Per-physical-tenant registry of {@link HikariDataSource} pools and their detected {@link
 * VendorDatabaseProperties}. Each pool is reached through a {@link SwappableDataSource}, which
 * moves to a new pool when the tenant's username or password changes.
 *
 * <p>Each entry is built from a physical-tenant-scoped {@link Rdbms} configuration (URL,
 * credentials, connection-pool tuning). Vendor properties are resolved once at construction time,
 * through {@link RdbmsVendorIdProvider} — from configuration or the JDBC URL where it can be, so
 * that constructing this registry does not depend on any tenant's database being reachable.
 *
 * <p>While the per-physical-tenant configuration surface (see {@code camunda.physical-tenants.*})
 * is being delivered as a separate prerequisite, this class is wired with a single {@code default}
 * physical tenant built from the cluster-wide {@code camunda.data.secondary-storage.rdbms.*} block.
 */
public final class RdbmsDataSources implements AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(RdbmsDataSources.class);
  private static final String EXPORTER_TRANSACTION_ISOLATION = "TRANSACTION_READ_COMMITTED";
  private static final String MYSQL_REWRITE_BATCHED_STATEMENTS_PROPERTY =
      "rewriteBatchedStatements";
  private static final String MARIADB_USE_BULK_STMTS_PROPERTY = "useBulkStmts";

  private final Map<String, SwappableDataSource> dataSources = new LinkedHashMap<>();
  private final Map<String, SwappableDataSource> exporterDataSources = new LinkedHashMap<>();
  private final Map<String, MeterRegistry> tenantMeterRegistries = new LinkedHashMap<>();
  private final Map<String, VendorDatabaseProperties> vendorProperties = new LinkedHashMap<>();
  private final List<AutoCloseable> registrations = new ArrayList<>();

  private RdbmsDataSources() {}

  /**
   * @param meterRegistry the cluster-wide registry each physical tenant's HikariCP metrics are
   *     forwarded to. Each tenant gets its own {@link MicrometerUtil#wrap wrapped registry} tagging
   *     metrics with {@link PartitionKeyNames#PHYSICAL_TENANT}, consistent with the other
   *     physical-tenant-scoped RDBMS metrics (e.g. {@code
   *     PhysicalTenantsRdbmsTableRowCountMetrics}).
   */
  public static RdbmsDataSources of(
      final Map<String, Rdbms> physicalTenantConfigs, final MeterRegistry meterRegistry)
      throws IOException {
    return of(physicalTenantConfigs, meterRegistry, null, physicalTenantId -> Optional.empty());
  }

  /**
   * @param clients if given, each pool is registered with it to take a new username and password
   *     while it runs
   * @param threadGroups the thread group of each physical tenant's actors, if it has its own, in
   *     which a new exporter pool starts its threads
   */
  public static RdbmsDataSources of(
      final Map<String, Rdbms> physicalTenantConfigs,
      final MeterRegistry meterRegistry,
      final @Nullable RefreshableClients clients,
      final Function<String, Optional<ThreadGroup>> threadGroups)
      throws IOException {
    final var result = new RdbmsDataSources();
    for (final var entry : physicalTenantConfigs.entrySet()) {
      final var currentPhysicalTenantId = entry.getKey();
      final var rdbms = entry.getValue();
      try {
        final var tenantMeterRegistry =
            result.registerTenantMeterRegistry(currentPhysicalTenantId, meterRegistry);
        final var ds =
            swappableDataSource(
                "rdbms",
                "camunda-rdbms-" + currentPhysicalTenantId,
                rdbms,
                rdbms.getConnectionPool(),
                null,
                tenantMeterRegistry,
                () -> Optional.empty());
        result.dataSources.put(currentPhysicalTenantId, ds);
        // The flush asks MyBatis for READ COMMITTED, but MyBatis-Spring's transaction factory
        // ignores that request, so the pool has to set it. Without it, MySQL and MariaDB run the
        // flush at REPEATABLE READ and history cleanup gap-locks block its inserts.
        final var exporterDs =
            swappableDataSource(
                "rdbms-exporter",
                "camunda-rdbms-exporter-" + currentPhysicalTenantId,
                rdbms,
                rdbms.getExporterConnectionPool(),
                EXPORTER_TRANSACTION_ISOLATION,
                tenantMeterRegistry,
                () -> threadGroups.apply(currentPhysicalTenantId));
        result.exporterDataSources.put(currentPhysicalTenantId, exporterDs);
        if (clients != null) {
          result.register(clients, currentPhysicalTenantId, ds);
          result.register(clients, currentPhysicalTenantId, exporterDs);
        }
        final var databaseId =
            vendorIdFor(currentPhysicalTenantId, rdbms, ds, physicalTenantConfigs.size());
        result.vendorProperties.put(
            currentPhysicalTenantId, VendorDatabasePropertiesLoader.load(databaseId));
      } catch (final IOException | RuntimeException e) {
        LOGGER.error(
            "Failed to initialize RDBMS datasource for physical tenant {}",
            currentPhysicalTenantId,
            e);
        result.close();
        throw e;
      }
    }
    return result;
  }

  /**
   * The tenant's vendor id, from configuration or its JDBC URL where either settles it, and only
   * otherwise from its database.
   *
   * <p>Reading it from the database is the one step of building a tenant that needs that database
   * to be up, so it is reported before it is attempted rather than after it succeeds — what costs
   * the isolation is the attempt, not its outcome. It is a warning only where there is isolation to
   * lose: on a single-tenant node the tenant has nobody to take down but itself, so the same line
   * goes to debug rather than firing on every start of a deployment that is doing nothing wrong.
   */
  private static String vendorIdFor(
      final String physicalTenantId,
      final Rdbms rdbms,
      final DataSource dataSource,
      final int physicalTenantCount) {
    final var fromConfiguration = RdbmsVendorIdProvider.resolve(physicalTenantId, rdbms);
    if (fromConfiguration.isPresent()) {
      return fromConfiguration.get();
    }

    final var report =
        "The JDBC URL of physical tenant '{}' does not name a database vendor, so it is read from"
            + " the database itself. Set {} so that it resolves from configuration instead: while"
            + " it is read over a connection, this tenant's database being unreachable fails"
            + " startup for every physical tenant on this node.";
    if (physicalTenantCount > 1) {
      LOGGER.warn(report, physicalTenantId, RdbmsVendorIdProvider.VENDOR_ID_PROPERTY);
    } else {
      LOGGER.debug(report, physicalTenantId, RdbmsVendorIdProvider.VENDOR_ID_PROPERTY);
    }

    final Optional<String> detected;
    try {
      detected = RdbmsVendorIdProvider.fromDatabaseProductName(dataSource);
    } catch (final RuntimeException notReached) {
      throw RdbmsVendorIdProvider.unresolvable(
          physicalTenantId,
          rdbms.getUrl(),
          "and connecting to its database to detect it failed",
          notReached);
    }
    return detected.orElseThrow(
        () ->
            RdbmsVendorIdProvider.unresolvable(
                physicalTenantId,
                rdbms.getUrl(),
                "or from the database product name it reports",
                null));
  }

  private void register(
      final RefreshableClients clients,
      final String physicalTenantId,
      final RefreshableClient client) {
    registrations.add(clients.register(physicalTenantId, client));
  }

  private MeterRegistry registerTenantMeterRegistry(
      final String physicalTenantId, final MeterRegistry meterRegistry) {
    final var tenantMeterRegistry =
        MicrometerUtil.wrap(
            meterRegistry, Tags.of(PartitionKeyNames.PHYSICAL_TENANT.asString(), physicalTenantId));
    tenantMeterRegistries.put(physicalTenantId, tenantMeterRegistry);
    return tenantMeterRegistry;
  }

  public Set<String> physicalTenantIds() {
    return dataSources.keySet();
  }

  public DataSource dataSourceFor(final String physicalTenantId) {
    final var ds = dataSources.get(physicalTenantId);
    if (ds == null) {
      throw new IllegalArgumentException(
          "No DataSource configured for physical tenant " + physicalTenantId);
    }
    return ds;
  }

  /** The pool used only by the RDBMS exporter, so that readers cannot starve it. */
  public DataSource exporterDataSourceFor(final String physicalTenantId) {
    final var ds = exporterDataSources.get(physicalTenantId);
    if (ds == null) {
      throw new IllegalArgumentException(
          "No exporter DataSource configured for physical tenant " + physicalTenantId);
    }
    return ds;
  }

  public Map<String, DataSource> dataSources() {
    return Map.copyOf(dataSources);
  }

  public VendorDatabaseProperties vendorPropertiesFor(final String physicalTenantId) {
    final var props = vendorProperties.get(physicalTenantId);
    if (props == null) {
      throw new IllegalArgumentException(
          "No VendorDatabaseProperties configured for physical tenant " + physicalTenantId);
    }
    return props;
  }

  @Override
  public void close() {
    // stop refreshing the pools before closing them, and close them before their wrapped
    // registries so neither is left dangling
    registrations.forEach(RdbmsDataSources::closeQuietly);
    dataSources.values().forEach(SwappableDataSource::close);
    exporterDataSources.values().forEach(SwappableDataSource::close);
    tenantMeterRegistries.values().forEach(MicrometerUtil::close);
  }

  private static SwappableDataSource swappableDataSource(
      final String name,
      final String poolName,
      final Rdbms rdbms,
      final RdbmsConnectionPool pool,
      final @Nullable String transactionIsolation,
      final MeterRegistry meterRegistry,
      final Supplier<Optional<ThreadGroup>> threadGroup) {
    final var metrics = new SwappablePoolMetrics(poolName, meterRegistry);
    return new SwappableDataSource(
        name,
        poolName,
        rdbms.getUsername(),
        rdbms.getPassword(),
        (newPoolName, username, password) ->
            buildDataSource(
                newPoolName, rdbms, username, password, pool, transactionIsolation, metrics),
        metrics,
        pool.getConnectionTimeout(),
        pool.getValidationTimeout(),
        refreshThreads(poolName, threadGroup));
  }

  /**
   * Makes the threads that build and check a new pool. The pool starts its own threads from them,
   * in their thread group, which the exporter pool takes from its tenant's actors as the first pool
   * does.
   */
  private static ThreadFactory refreshThreads(
      final String poolName, final Supplier<Optional<ThreadGroup>> threadGroup) {
    final var count = new AtomicInteger();
    return task -> {
      final var thread =
          Thread.ofPlatform().name(poolName + "-refresh-" + count.getAndIncrement()).daemon();
      threadGroup.get().ifPresent(thread::group);
      return thread.unstarted(task);
    };
  }

  @VisibleForTesting
  static HikariDataSource buildDataSource(
      final String poolName,
      final Rdbms rdbms,
      final @Nullable String username,
      final @Nullable String password,
      final RdbmsConnectionPool pool,
      final @Nullable String transactionIsolation,
      final MetricsTrackerFactory metrics) {
    final var ds = new HikariDataSource();
    ds.setPoolName(poolName);
    ds.setJdbcUrl(rdbms.getUrl());
    ds.setUsername(username);
    ds.setPassword(password);
    final var driver = DatabaseDriver.fromJdbcUrl(rdbms.getUrl());
    final var driverClassName = driver.getDriverClassName();
    if (driverClassName != null) {
      ds.setDriverClassName(driverClassName);
    }
    enableVendorBatchStatements(rdbms, driver, ds);

    ds.setMaximumPoolSize(pool.getMaximumPoolSize());
    ds.setMinimumIdle(pool.getMinimumIdle());
    ds.setConnectionTimeout(pool.getConnectionTimeout().toMillis());
    ds.setIdleTimeout(pool.getIdleTimeout().toMillis());
    ds.setMaxLifetime(pool.getMaxLifetime().toMillis());
    ds.setLeakDetectionThreshold(pool.getLeakDetectionThreshold().toMillis());
    ds.setKeepaliveTime(pool.getKeepaliveTime().toMillis());
    ds.setValidationTimeout(pool.getValidationTimeout().toMillis());
    ds.setMetricsTrackerFactory(metrics);
    ds.setAutoCommit(false);
    if (transactionIsolation != null) {
      ds.setTransactionIsolation(transactionIsolation);
    }
    return ds;
  }

  private static void enableVendorBatchStatements(
      final Rdbms rdbms, final DatabaseDriver driver, final HikariDataSource ds) {
    if (rdbms.isRewriteBatchedStatements()) {
      final var vendor = RdbmsVendorIdProvider.unwrapVendorDriver(driver, rdbms.getUrl());
      if (vendor == DatabaseDriver.MYSQL
          && !urlSpecifiesProperty(rdbms.getUrl(), MYSQL_REWRITE_BATCHED_STATEMENTS_PROPERTY)) {
        ds.addDataSourceProperty(MYSQL_REWRITE_BATCHED_STATEMENTS_PROPERTY, "true");
      } else if (vendor == DatabaseDriver.MARIADB
          && !urlSpecifiesProperty(rdbms.getUrl(), MARIADB_USE_BULK_STMTS_PROPERTY)) {
        ds.addDataSourceProperty(MARIADB_USE_BULK_STMTS_PROPERTY, "true");
      }
    }
  }

  /**
   * Checks whether the given JDBC URL already explicitly sets the given query parameter, so that an
   * operator's own choice in the connection URL is never silently overridden by a driver-specific
   * property added here.
   */
  private static boolean urlSpecifiesProperty(final String url, final String propertyName) {
    return Pattern.compile("[?&]" + Pattern.quote(propertyName) + "=", Pattern.CASE_INSENSITIVE)
        .matcher(url)
        .find();
  }

  private static void closeQuietly(final AutoCloseable registration) {
    try {
      registration.close();
    } catch (final Exception e) {
      LOGGER.debug("Failed to stop refreshing an RDBMS data source", e);
    }
  }
}
