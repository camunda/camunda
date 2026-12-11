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
 * secret. When the value of one of them changes, the exporter is restarted with its new arguments:
 * an exporter that comes with Camunda once they're checked, and any other without a check.
 */
public final class RefreshableExporters implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(RefreshableExporters.class);
  private static final Duration RESTART_TIMEOUT = Duration.ofMinutes(1);
  private static final Check NO_CHECK = args -> {};

  private final List<AutoCloseable> registrations;

  private RefreshableExporters(final List<AutoCloseable> registrations) {
    this.registrations = registrations;
  }

  /**
   * Registers the exporters of each tenant to take new values.
   *
   * @param configurations the resolved configuration of each tenant
   * @param exporters the exporters of each tenant, as the broker loaded them
   * @param checks how to check the new arguments of an exporter that comes with Camunda, if they
   *     can be checked; one whose arguments can't isn't registered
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
                final var check =
                    comesWithCamunda(exporter) ? checks.apply(exporter) : Optional.of(NO_CHECK);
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

  private static boolean comesWithCamunda(final ExporterCfg exporter) {
    return !SecretReferenceProperties.exporterArguments(exporter.getClassName()).isEmpty();
  }

  /**
   * The properties that set the arguments of the given exporter that accept a reference, each
   * mapped to the path of the argument it sets: the keys of the maps and the indices of the lists
   * it's in.
   *
   * <p>For an exporter that comes with Camunda, these are its credential arguments, each set by its
   * property under {@code data.exporters}; when that is unset, the username and password of the
   * Camunda exporter that is configured from the secondary storage are set by the secondary
   * storage's. For any other exporter, they are all its text arguments.
   */
  private static Map<String, List<Object>> arguments(
      final Camunda configuration, final String exporterId, final ExporterCfg exporter) {
    final Map<String, List<Object>> arguments = new LinkedHashMap<>();
    final var own = configuration.getData().getExporters().get(exporterId);
    final var prefix = "data.exporters.%s.args".formatted(exporterId);
    if (!comesWithCamunda(exporter)) {
      if (own != null && own.getArgs() != null) {
        textArguments(own.getArgs(), prefix, List.of(), arguments);
      }
      return arguments;
    }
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
              final List<Object> path = List.of((Object[]) argument.split("\\."));
              if (own != null && valueAt(own.getArgs(), path) != null) {
                arguments.put(prefix + "." + argument, path);
              } else if (configuredFromSecondaryStorage) {
                arguments.put(
                    "data.secondary-storage.%s.%s"
                        .formatted(database.databaseName(), path.getLast()),
                    path);
              }
            });
    return arguments;
  }

  /**
   * Adds each text in the given value with the property that holds it, named as the configuration
   * names it, such as {@code data.exporters.custom.args.auth.token}. Spring binds a list in the
   * arguments as a map of its indices, so its elements are named like {@code
   * data.exporters.custom.args.hosts.0}.
   */
  private static void textArguments(
      final @Nullable Object value,
      final String property,
      final List<Object> path,
      final Map<String, List<Object>> arguments) {
    switch (value) {
      case final String ignored -> arguments.put(property, path);
      case final Map<?, ?> map ->
          map.forEach(
              (key, nested) ->
                  textArguments(nested, property + "." + key, append(path, key), arguments));
      case final List<?> list -> {
        for (var i = 0; i < list.size(); i++) {
          textArguments(list.get(i), property + "[" + i + "]", append(path, i), arguments);
        }
      }
      case null, default -> {}
    }
  }

  private static List<Object> append(final List<Object> path, final Object step) {
    final List<Object> appended = new ArrayList<>(path);
    appended.add(step);
    return List.copyOf(appended);
  }

  private static @Nullable Object valueAt(
      final @Nullable Map<String, ?> args, final List<Object> path) {
    Object value = args;
    for (final var key : path) {
      if (!(value instanceof final Map<?, ?> map)) {
        return null;
      }
      value = map.get(key);
    }
    return value;
  }

  /**
   * Puts the value at the given path in the arguments, adding the maps it's in where they're
   * missing.
   *
   * @throws IllegalStateException if the arguments have a different shape, such as a list shorter
   *     than the path's index
   */
  @SuppressWarnings("unchecked")
  private static void putValue(
      final Map<String, @Nullable Object> args, final List<Object> path, final String value) {
    Object container = args;
    for (var i = 0; i < path.size(); i++) {
      final var step = path.get(i);
      final var last = i == path.size() - 1;
      if (container instanceof final Map<?, ?> map && step instanceof final String key) {
        final var nested = (Map<String, @Nullable Object>) map;
        if (last) {
          nested.put(key, value);
        } else {
          container =
              nested.compute(
                  key,
                  (ignored, existing) ->
                      existing instanceof Map<?, ?> || existing instanceof List<?>
                          ? existing
                          : new LinkedHashMap<String, @Nullable Object>());
        }
      } else if (container instanceof final List<?> list
          && step instanceof final Integer index
          && index < list.size()) {
        final var nested = (List<@Nullable Object>) list;
        if (last) {
          nested.set(index, value);
        } else {
          container = nested.get(index);
        }
      } else {
        throw new IllegalStateException(
            "The exporter's arguments have no place for the value at " + path);
      }
    }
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
    private final Map<String, List<Object>> arguments;
    private final Check check;
    private final Restart restart;
    private Map<String, @Nullable Object> args;

    private Exporter(
        final String physicalTenantId,
        final String exporterId,
        final Map<String, List<Object>> arguments,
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
            final var path = arguments.get(property);
            if (path != null) {
              putValue(next, path, value);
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
