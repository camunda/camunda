/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.exporter;

import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.SecretReferenceProperties;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.secretstore.refresh.RefreshableClient;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The exporters of each physical tenant on this node whose arguments can refer to a configuration
 * secret. When the value of one of them changes, the exporter's new arguments are checked, and then
 * the exporter is restarted with them.
 */
public final class RefreshableExporters implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(RefreshableExporters.class);
  private static final Duration RESTART_TIMEOUT = Duration.ofMinutes(1);

  private final List<AutoCloseable> registrations;

  private RefreshableExporters(final List<AutoCloseable> registrations) {
    this.registrations = registrations;
  }

  /**
   * Registers the exporters of each tenant to take new values.
   *
   * @param configurations the resolved configuration of each tenant
   * @param exporters the exporters of each tenant, as the broker loaded them
   * @param checks how to check the new arguments of an exporter, if it can be checked; an exporter
   *     that can't is not registered
   */
  public static RefreshableExporters register(
      final Map<String, Camunda> configurations,
      final Map<String, Map<String, ExporterCfg>> exporters,
      final RefreshableClients clients,
      final Function<ExporterCfg, Optional<Check>> checks,
      final Restart restart) {
    final List<AutoCloseable> registrations = new ArrayList<>();
    exporters.forEach(
        (tenantId, tenantExporters) -> {
          final var configuration = configurations.get(tenantId);
          if (configuration == null) {
            return;
          }
          tenantExporters.forEach(
              (exporterId, exporter) -> {
                final var arguments = arguments(configuration, exporterId, exporter);
                if (arguments.isEmpty()) {
                  return;
                }
                final var check = checks.apply(exporter);
                if (check.isPresent()) {
                  registrations.add(
                      clients.register(
                          tenantId,
                          new Exporter(
                              tenantId,
                              exporterId,
                              arguments,
                              copy(exporter.getArgs()),
                              check.get(),
                              restart)));
                }
              });
        });
    return new RefreshableExporters(registrations);
  }

  /** Stops taking new values. */
  @Override
  public void close() {
    registrations.forEach(
        registration -> {
          try {
            registration.close();
          } catch (final Exception e) {
            LOG.debug("Failed to stop refreshing an exporter", e);
          }
        });
  }

  /**
   * The properties that set the arguments of the given exporter that accept a reference, each
   * mapped to the argument it sets. The exporter's own argument is set by its property under {@code
   * data.exporters}; when that is unset, the username and password of the Camunda exporter that is
   * configured from the secondary storage are set by the secondary storage's.
   */
  private static Map<String, String> arguments(
      final Camunda configuration, final String exporterId, final ExporterCfg exporter) {
    final Map<String, String> arguments = new LinkedHashMap<>();
    final var own = configuration.getData().getExporters().get(exporterId);
    final var secondaryStorage = configuration.getData().getSecondaryStorage();
    final var database = secondaryStorage.getDocumentBasedDatabase();
    final var configuredFromSecondaryStorage =
        BrokerBasedPropertiesOverride.CAMUNDA_EXPORTER_NAME.equals(exporterId)
            && secondaryStorage.getAutoconfigureCamundaExporter()
            && database != null;
    SecretReferenceProperties.exporterArguments(exporter.getClassName())
        .keySet()
        .forEach(
            argument -> {
              if (own != null && valueAt(own.getArgs(), argument) != null) {
                arguments.put(
                    "data.exporters.%s.args.%s".formatted(exporterId, argument), argument);
              } else if (configuredFromSecondaryStorage) {
                final var field = argument.substring(argument.lastIndexOf('.') + 1);
                arguments.put(
                    "data.secondary-storage.%s.%s".formatted(database.databaseName(), field),
                    argument);
              }
            });
    return arguments;
  }

  private static @Nullable Object valueAt(
      final @Nullable Map<String, ?> args, final String argument) {
    Object value = args;
    for (final var key : argument.split("\\.")) {
      if (!(value instanceof final Map<?, ?> map)) {
        return null;
      }
      value = map.get(key);
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  private static void putValue(
      final Map<String, @Nullable Object> args, final String argument, final String value) {
    final var keys = argument.split("\\.");
    var map = args;
    for (var i = 0; i < keys.length - 1; i++) {
      map =
          (Map<String, @Nullable Object>)
              map.compute(
                  keys[i],
                  (key, nested) ->
                      nested instanceof final Map<?, ?> existing
                          ? existing
                          : new LinkedHashMap<String, @Nullable Object>());
    }
    map.put(keys[keys.length - 1], value);
  }

  /** Copies the arguments deeply, so that changing the copy leaves them as they are. */
  private static Map<String, @Nullable Object> copy(final @Nullable Map<String, ?> args) {
    final Map<String, @Nullable Object> copy = new LinkedHashMap<>();
    if (args != null) {
      args.forEach((key, value) -> copy.put(key, copyValue(value)));
    }
    return copy;
  }

  @SuppressWarnings("unchecked")
  private static @Nullable Object copyValue(final @Nullable Object value) {
    return switch (value) {
      case final Map<?, ?> map -> copy((Map<String, ?>) map);
      case final List<?> list -> {
        final List<@Nullable Object> copy = new ArrayList<>();
        list.forEach(element -> copy.add(copyValue(element)));
        yield copy;
      }
      case null, default -> value;
    };
  }

  /** Checks an exporter's new arguments against the service it connects to. */
  @FunctionalInterface
  public interface Check {

    /**
     * @throws Exception if the service can't be reached or doesn't accept the arguments, preferably
     *     a {@link io.camunda.secretstore.refresh.ClientCheckException} that says which
     */
    void check(Map<String, ?> args) throws Exception;
  }

  /** Restarts an exporter of a tenant with new arguments, on every partition of this node. */
  @FunctionalInterface
  public interface Restart {

    /**
     * @return a future completed once each partition has closed the exporter's current instance
     */
    CompletableFuture<Void> restart(
        String physicalTenantId, String exporterId, Map<String, @Nullable Object> args);
  }

  /** One exporter of a tenant, which restarts once its new arguments are checked. */
  private static final class Exporter implements RefreshableClient {

    private final String physicalTenantId;
    private final String exporterId;
    private final Map<String, String> arguments;
    private final Check check;
    private final Restart restart;
    private Map<String, @Nullable Object> args;

    private Exporter(
        final String physicalTenantId,
        final String exporterId,
        final Map<String, String> arguments,
        final Map<String, @Nullable Object> args,
        final Check check,
        final Restart restart) {
      this.physicalTenantId = physicalTenantId;
      this.exporterId = exporterId;
      this.arguments = Map.copyOf(arguments);
      this.args = args;
      this.check = check;
      this.restart = restart;
    }

    @Override
    public String name() {
      return "exporter '%s'".formatted(exporterId);
    }

    @Override
    public Set<String> properties() {
      return arguments.keySet();
    }

    @Override
    public void refresh(final Map<String, String> values) {
      final var next = copy(args);
      values.forEach(
          (property, value) -> {
            final var argument = arguments.get(property);
            if (argument != null) {
              putValue(next, argument, value);
            }
          });
      try {
        check.check(next);
      } catch (final Exception e) {
        throw new ClientRefreshException(
            "The new arguments of %s failed their check".formatted(name()), e);
      }
      try {
        restart
            .restart(physicalTenantId, exporterId, next)
            .get(RESTART_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new ClientRefreshException("Interrupted while restarting %s".formatted(name()), e);
      } catch (final ExecutionException e) {
        throw new ClientRefreshException("Failed to restart %s".formatted(name()), e.getCause());
      } catch (final TimeoutException e) {
        throw new ClientRefreshException(
            "%s didn't finish restarting within %s".formatted(name(), RESTART_TIMEOUT), e);
      }
      args = next;
    }
  }
}
