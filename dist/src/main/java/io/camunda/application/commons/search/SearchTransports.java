/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.SearchEngineConnectPropertiesOverride.Converter;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.transport.Credentials;
import io.camunda.search.connect.transport.ReplaceableTransports;
import io.camunda.search.connect.transport.TransportLeases;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.secretstore.refresh.RefreshableClient;
import io.camunda.secretstore.refresh.SwappableClient;
import io.camunda.util.DurationUtil;
import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rotates credentials for each physical tenant's Elasticsearch or OpenSearch clients by replacing
 * their transports.
 */
@NullMarked
public final class SearchTransports implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(SearchTransports.class);
  private static final Duration BUILD_TIMEOUT = Duration.ofMinutes(1);

  // the defaults of ElasticsearchConnector and OpensearchConnector
  private static final Duration CONNECTION_REQUEST_TIMEOUT = Duration.ofMinutes(3);
  private static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 5_000;
  private static final int DEFAULT_SOCKET_TIMEOUT_MILLIS = 30_000;

  private static final Duration DRAIN_MARGIN = Duration.ofSeconds(30);
  private static final Duration LONGEST_DRAIN = Duration.ofHours(1);

  private final Map<String, TenantTransports> tenants;
  private final List<AutoCloseable> registrations = new ArrayList<>();

  private SearchTransports(final Map<String, TenantTransports> tenants) {
    this.tenants = tenants;
  }

  public static SearchTransports of(
      final Map<String, Camunda> physicalTenants, final RefreshableClients clients) {
    return of(physicalTenants, clients, tenantId -> Optional.empty());
  }

  static SearchTransports of(
      final Map<String, Camunda> physicalTenants,
      final RefreshableClients clients,
      final Function<String, Optional<ThreadGroup>> threadGroups) {
    final Map<String, TenantTransports> tenants = new LinkedHashMap<>();
    physicalTenants.forEach(
        (tenantId, camunda) -> {
          final var database = camunda.getData().getSecondaryStorage().getDocumentBasedDatabase();
          if (database == null) {
            return;
          }
          final var connect = new Converter(camunda).convert();
          // Only the connector knows whether AWS authentication succeeded or it fell back to basic.
          tenants.put(
              tenantId,
              new TenantTransports(
                  database.databaseName(),
                  SearchConnectionCheck.readingSchemaVersion(
                      connect.getTypeEnum().isElasticSearch(),
                      connect.getIndexPrefix(),
                      database.isHealthCheckEnabled()),
                  drainTimeout(connect),
                  refreshThreads(tenantId, threadGroups)));
        });
    final var transports = new SearchTransports(Map.copyOf(tenants));
    tenants.forEach(
        (tenantId, tenant) -> transports.registrations.add(clients.register(tenantId, tenant)));
    return transports;
  }

  private static ThreadFactory refreshThreads(
      final String tenantId, final Function<String, Optional<ThreadGroup>> threadGroups) {
    final var count = new AtomicInteger();
    return task -> {
      final var thread =
          Thread.ofPlatform()
              .name("search-transport-" + tenantId + "-" + count.getAndIncrement())
              .daemon();
      // A tenant only gets its own scheduler when its first partition actor starts.
      threadGroups.apply(tenantId).ifPresent(thread::group);
      return thread.unstarted(task);
    };
  }

  /**
   * Allow in-flight requests to retry across all hosts. Cap the wait at one hour even when timeouts
   * are disabled.
   */
  static Duration drainTimeout(final ConnectConfiguration connect) {
    final var connectTimeout =
        Objects.requireNonNullElse(connect.getConnectTimeout(), DEFAULT_CONNECT_TIMEOUT_MILLIS);
    final var socketTimeout =
        Objects.requireNonNullElse(connect.getSocketTimeout(), DEFAULT_SOCKET_TIMEOUT_MILLIS);
    if (socketTimeout <= 0 || connectTimeout <= 0) {
      return LONGEST_DRAIN;
    }
    final var hosts = connect.getUrls() == null ? 1 : Math.max(1, connect.getUrls().size());
    final var drain =
        CONNECTION_REQUEST_TIMEOUT
            .plusMillis((long) hosts * (connectTimeout + socketTimeout))
            .plus(DRAIN_MARGIN);
    return DurationUtil.min(drain, LONGEST_DRAIN);
  }

  /** Enables credential rotation for clients built from this configuration. */
  public void attach(final String physicalTenantId, final ConnectConfiguration connect) {
    final var tenant = tenants.get(physicalTenantId);
    if (tenant != null) {
      connect.replaceableTransports(tenant);
    }
  }

  /** Unregisters refresh callbacks. Clients own and close their transports. */
  @Override
  public void close() {
    registrations.forEach(SearchTransports::closeQuietly);
  }

  private static void closeQuietly(final AutoCloseable registration) {
    try {
      registration.close();
    } catch (final Exception e) {
      LOG.debug("Failed to stop refreshing search transports", e);
    }
  }

  private static final class TenantTransports implements RefreshableClient, ReplaceableTransports {

    private final String name;
    private final String usernameProperty;
    private final String passwordProperty;
    private final SearchConnectionCheck check;
    private final Duration drainTimeout;
    private final ThreadFactory threads;
    // Insertion order lets the oldest client validate credentials first.
    private final Set<Transport<?>> live = new CopyOnWriteArraySet<>();
    private Map<String, String> values = Map.of();

    private TenantTransports(
        final String databaseName,
        final SearchConnectionCheck check,
        final Duration drainTimeout,
        final ThreadFactory threads) {
      name = databaseName;
      usernameProperty = "data.secondary-storage.%s.username".formatted(databaseName);
      passwordProperty = "data.secondary-storage.%s.password".formatted(databaseName);
      this.check = check;
      this.drainTimeout = drainTimeout;
      this.threads = threads;
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public Set<String> properties() {
      return Set.of(usernameProperty, passwordProperty);
    }

    /**
     * Validate credentials on one client before updating the rest. Don't roll back successful
     * updates on partial failure: the old password may already be invalid.
     */
    @Override
    public void refresh(final Map<String, String> values) {
      refreshOne(values);
      final List<Transport<?>> rest;
      synchronized (this) {
        this.values = Map.copyOf(values);
        rest = pending(values);
      }
      final var failure = refreshAll(rest, values);
      if (failure != null) {
        throw failure;
      }
    }

    private @Nullable ClientRefreshException refreshAll(
        final List<Transport<?>> transports, final Map<String, String> values) {
      ClientRefreshException failure = null;
      for (final var transport : transports) {
        try {
          transport.refresh(values, false);
        } catch (final ClientRefreshException e) {
          if (!live.contains(transport)) {
            // The client closed during refresh.
            continue;
          }
          if (failure == null) {
            failure = e;
          } else {
            failure.addSuppressed(e);
          }
        }
      }
      return failure;
    }

    private void refreshOne(final Map<String, String> values) {
      final List<Transport<?>> pending;
      synchronized (this) {
        pending = pending(values);
      }
      for (final var transport : pending) {
        try {
          transport.refresh(values, true);
          return;
        } catch (final ClientRefreshException e) {
          if (live.contains(transport)) {
            throw e;
          }
        }
      }
    }

    private List<Transport<?>> pending(final Map<String, String> values) {
      return live.stream().filter(transport -> !transport.values.equals(values)).toList();
    }

    @Override
    public synchronized <T extends Closeable> TransportLeases<T> leases(
        final Credentials credentials, final Function<Credentials, T> factory) {
      final var transport = new Transport<>(this, credentials, factory, values);
      live.add(transport);
      return transport;
    }

    private Credentials credentials(
        final Credentials configured, final Map<String, String> values) {
      return new Credentials(
          values.getOrDefault(usernameProperty, configured.username()),
          values.getOrDefault(passwordProperty, configured.password()));
    }
  }

  private static final class Transport<T extends Closeable> extends SwappableClient<T>
      implements TransportLeases<T> {

    private final TenantTransports tenant;
    private final Credentials configured;
    private final Function<Credentials, T> factory;
    private volatile Map<String, String> values;
    private volatile boolean checking;

    private Transport(
        final TenantTransports tenant,
        final Credentials configured,
        final Function<Credentials, T> factory,
        final Map<String, String> values) {
      super(
          tenant.name,
          tenant.properties(),
          factory.apply(tenant.credentials(configured, values)),
          BUILD_TIMEOUT,
          tenant.drainTimeout,
          tenant.threads);
      this.tenant = tenant;
      this.configured = configured;
      this.factory = factory;
      this.values = values;
    }

    private void refresh(final Map<String, String> values, final boolean check) {
      checking = check;
      try {
        refresh(values);
        this.values = Map.copyOf(values);
      } finally {
        checking = false;
      }
    }

    @Override
    protected T build(final Map<String, String> values) {
      return factory.apply(tenant.credentials(configured, values));
    }

    @Override
    protected void check(final T transport) throws Exception {
      if (checking) {
        tenant.check.check(transport);
      }
    }

    @Override
    public TransportLeases.Lease<T> acquire() {
      final var lease = lease();
      return new TransportLeases.Lease<>() {
        @Override
        public T transport() {
          return lease.client();
        }

        @Override
        public void close() {
          lease.close();
        }
      };
    }

    @Override
    public void close() {
      tenant.live.remove(this);
      super.close();
    }
  }
}
