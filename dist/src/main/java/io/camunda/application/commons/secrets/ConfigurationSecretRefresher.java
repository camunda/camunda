/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

import io.camunda.application.commons.secrets.TenantSecretRefresh.Source;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs a {@link TenantSecretRefresh} for each physical tenant on this node, at the tenant's refresh
 * interval. Each run is timed from the start of the one before, so a slow run doesn't delay the
 * next.
 */
public final class ConfigurationSecretRefresher implements AutoCloseable {

  /**
   * Unlike the system clock, never moves back, so a backoff can't grow when the clock is set. The
   * scheduler measures delays with the same clock, so a run never starts before the time it was
   * scheduled for.
   */
  static final InstantSource MONOTONIC = () -> Instant.EPOCH.plusNanos(System.nanoTime());

  private static final Logger LOG = LoggerFactory.getLogger(ConfigurationSecretRefresher.class);

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().name("configuration-secret-refresh").daemon().factory());
  private final ExecutorService runs =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name("configuration-secret-refresh-", 0).factory());

  private final Duration retryDelay;
  private final InstantSource clock;

  public ConfigurationSecretRefresher(
      final PhysicalTenantResolver resolver,
      final ConfigurationSecretStores stores,
      final ConfigurationReferences references,
      final RefreshableClients clients,
      final ConfigurationSecretRefreshReport report) {
    this(
        refreshes(resolver, stores, references, clients, report),
        TenantSecretRefresh.INITIAL_BACKOFF,
        MONOTONIC);
  }

  /**
   * @param refreshes the refresh of each physical tenant
   * @param retryDelay how long to wait after a run that failed unexpectedly
   * @param clock times each run
   */
  ConfigurationSecretRefresher(
      final Map<String, TenantRefresh> refreshes,
      final Duration retryDelay,
      final InstantSource clock) {
    this.retryDelay = retryDelay;
    this.clock = clock;
    refreshes.forEach((tenantId, refresh) -> schedule(tenantId, refresh, refresh.firstDelay()));
  }

  private static Map<String, TenantRefresh> refreshes(
      final PhysicalTenantResolver resolver,
      final ConfigurationSecretStores stores,
      final ConfigurationReferences references,
      final RefreshableClients clients,
      final ConfigurationSecretRefreshReport report) {
    final Map<String, TenantRefresh> refreshes = new LinkedHashMap<>();
    SecretStoreConfiguration.secretsDefaultFirst(resolver)
        .forEach(
            (tenantId, secrets) -> {
              final Duration interval;
              try {
                interval = secrets.getRefreshInterval();
              } catch (final IllegalArgumentException e) {
                throw new IllegalArgumentException(
                    "Physical tenant '%s' has an invalid secrets configuration: %s"
                        .formatted(tenantId, e.getMessage()),
                    e);
              }
              final var refresh =
                  tenantRefresh(
                      tenantId,
                      resolver.forPhysicalTenant(tenantId),
                      interval,
                      stores,
                      references,
                      clients,
                      report);
              refreshes.put(tenantId, new TenantRefresh(interval, refresh::run));
            });
    return refreshes;
  }

  /** Builds the refresh of one physical tenant from its resolved configuration. */
  static TenantSecretRefresh tenantRefresh(
      final String tenantId,
      final Camunda camunda,
      final Duration interval,
      final ConfigurationSecretStores stores,
      final ConfigurationReferences references,
      final RefreshableClients clients,
      final ConfigurationSecretRefreshReport report) {
    return new TenantSecretRefresh(
        tenantId,
        interval,
        List.of(
            new Source(
                "its configuration secrets store",
                () -> stores.forPhysicalTenant(tenantId),
                references.forPhysicalTenant(tenantId)),
            new Source(
                "the configuration secrets store of physical tenant '%s'"
                    .formatted(DEFAULT_PHYSICAL_TENANT_ID),
                () -> stores.forPhysicalTenant(DEFAULT_PHYSICAL_TENANT_ID),
                references.readFromRoot(tenantId))),
        camunda,
        () -> clients.forPhysicalTenant(tenantId),
        report);
  }

  private void schedule(final String tenantId, final TenantRefresh refresh, final Duration delay) {
    if (scheduler.isShutdown()) {
      return;
    }
    // rounded down to milliseconds, the next run could start before the retry time that the last
    // run set from its start, and skip that retry until the run after
    scheduler.schedule(
        () -> runs.execute(() -> run(tenantId, refresh)), delay.toNanos(), TimeUnit.NANOSECONDS);
  }

  private void run(final String tenantId, final TenantRefresh refresh) {
    final var started = clock.instant();
    var next = retryDelay;
    try {
      next = refresh.run().apply(started);
    } catch (final VirtualMachineError e) {
      throw e;
    } catch (final Throwable e) {
      LOG.warn("Physical tenant '{}' failed to refresh its configuration secrets", tenantId, e);
    } finally {
      try {
        final var remaining = next.minus(Duration.between(started, clock.instant()));
        schedule(tenantId, refresh, remaining.isNegative() ? Duration.ZERO : remaining);
      } catch (final RejectedExecutionException e) {
        // the node is shutting down
      }
    }
  }

  @Override
  public void close() {
    scheduler.shutdownNow();
    runs.shutdownNow();
  }

  /**
   * @param firstDelay how long to wait before the first run
   * @param run runs the refresh started at the given time, and returns how long to wait from that
   *     time until the next run
   */
  record TenantRefresh(Duration firstDelay, Function<Instant, Duration> run) {}
}
