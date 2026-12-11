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
import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ThreadFactory;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The transports of each physical tenant's Elasticsearch or OpenSearch clients on this node, which
 * move to the tenant's new username and password together.
 *
 * <p>Each client built from a configuration that is {@link #attach attached} here sends its
 * requests through a transport of its own, which can be replaced. When the tenant's username or
 * password changes, a new transport is built for one of the clients and checked against the
 * service, and then every client of the tenant gets a new transport. Each old transport is closed
 * once its running requests have finished, or once the longest a request may take has passed.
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

  /** Builds the transports of each tenant, and registers them to take new values. */
  public static SearchTransports of(
      final Map<String, Camunda> physicalTenants, final RefreshableClients clients) {
    final Map<String, TenantTransports> tenants = new LinkedHashMap<>();
    physicalTenants.forEach(
        (tenantId, camunda) -> {
          final var database = camunda.getData().getSecondaryStorage().getDocumentBasedDatabase();
          if (database == null) {
            return;
          }
          final var connect = new Converter(camunda).convert();
          if (connect.isAwsEnabled()) {
            // AWS OpenSearch authenticates with the node's AWS credentials
            return;
          }
          tenants.put(
              tenantId,
              new TenantTransports(
                  database.databaseName(),
                  SearchConnectionCheck.readingSchemaVersion(
                      connect.getTypeEnum().isElasticSearch(),
                      connect.getIndexPrefix(),
                      database.isHealthCheckEnabled()),
                  drainTimeout(connect),
                  Thread.ofPlatform()
                      .name("search-transport-" + tenantId + "-", 0)
                      .daemon()
                      .factory()));
        });
    final var transports = new SearchTransports(Map.copyOf(tenants));
    tenants.forEach(
        (tenantId, tenant) -> transports.registrations.add(clients.register(tenantId, tenant)));
    return transports;
  }

  /**
   * How long an old transport is kept for its running requests: the longest a request may take,
   * waiting for a connection, and then connecting and waiting for the response on each host in turn
   * (the client tries the next host when one fails). A socket timeout of 0 means the client waits
   * for a response forever, so the transport is kept for at most an hour.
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
    return drain.compareTo(LONGEST_DRAIN) < 0 ? drain : LONGEST_DRAIN;
  }

  /**
   * Builds each client of the given configuration over a transport that moves to the tenant's new
   * username and password.
   */
  public void attach(final String physicalTenantId, final ConnectConfiguration connect) {
    final var tenant = tenants.get(physicalTenantId);
    if (tenant != null) {
      connect.replaceableTransports(tenant);
    }
  }

  /** Stops taking new values. Each transport is closed by the client it was built for. */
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

  /** The transports of one tenant, which take its new values together. */
  private static final class TenantTransports implements RefreshableClient, ReplaceableTransports {

    private final String name;
    private final String usernameProperty;
    private final String passwordProperty;
    private final SearchConnectionCheck check;
    private final Duration drainTimeout;
    private final ThreadFactory threads;
    // in the order the clients were built, so the oldest client checks new values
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
     * Checks the new values with a new transport for one of the clients, and then moves the rest. A
     * client built meanwhile is built with the new values once they've been checked. While the
     * tenant has no clients, there is nothing to check the values with, and the next client is
     * built with them.
     *
     * <p>If another client can't be moved, those that were stay on the new values, which passed the
     * check (with a password changed in place, the previous one no longer works). The refresh
     * fails, so the same values are tried again later, and only the clients still on the previous
     * values are moved then.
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

    /** Moves the given transports to the values, and returns the failure if any can't be moved. */
    private @Nullable ClientRefreshException refreshAll(
        final List<Transport<?>> transports, final Map<String, String> values) {
      ClientRefreshException failure = null;
      for (final var transport : transports) {
        try {
          transport.refresh(values, false);
        } catch (final ClientRefreshException e) {
          if (!live.contains(transport)) {
            // its client was closed meanwhile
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

    /** Moves one of the clients to the new values after checking them, if there is one to move. */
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

  /** The transport of one client, which is replaced when the tenant's values change. */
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
