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
import io.camunda.exporter.CamundaExporter;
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
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Validates new credentials and restarts affected exporters when a tenant's configuration secrets
 * change.
 */
public final class RefreshableExporters implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(RefreshableExporters.class);
  private static final Duration CHECK_TIMEOUT = Duration.ofMinutes(1);
  private static final Duration RESTART_TIMEOUT = Duration.ofMinutes(1);

  private final List<AutoCloseable> registrations;

  private RefreshableExporters(final List<AutoCloseable> registrations) {
    this.registrations = registrations;
  }

  /**
   * @param configurations resolved tenant configurations
   * @param exporters exporters loaded by the broker, grouped by tenant
   * @param checks validation callbacks for exporters; those without a check are skipped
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
   * Maps configuration properties to exporter arguments. The Camunda exporter can inherit its
   * username and password from secondary storage unless explicitly overridden.
   */
  private static Map<String, String> arguments(
      final Camunda configuration, final String exporterId, final ExporterCfg exporter) {
    final Map<String, String> arguments = new LinkedHashMap<>();
    final var own = configuration.getData().getExporters().get(exporterId);
    final var secondaryStorage = configuration.getData().getSecondaryStorage();
    final var database = secondaryStorage.getDocumentBasedDatabase();
    final var configuredFromSecondaryStorage =
        BrokerBasedPropertiesOverride.CAMUNDA_EXPORTER_NAME.equals(exporterId)
            && CamundaExporter.class.getName().equals(exporter.getClassName())
            && secondaryStorage.getAutoconfigureCamundaExporter()
            && database != null;
    SecretReferenceProperties.exporterArguments(exporter.getClassName())
        .keySet()
        .forEach(
            argument -> {
              final var configured = own == null ? null : argumentPath(own.getArgs(), argument);
              final var bound = argumentPath(exporter.getArgs(), argument);
              final var path = bound == null ? argument : bound;
              if (configured != null) {
                arguments.put("data.exporters.%s.args.%s".formatted(exporterId, configured), path);
              } else if (configuredFromSecondaryStorage) {
                final var field = argument.substring(argument.lastIndexOf('.') + 1);
                arguments.put(
                    "data.secondary-storage.%s.%s".formatted(database.databaseName(), field), path);
              }
            });
    return arguments;
  }

  /** Secret tracking uses the original spelling; the broker may have normalized its copy. */
  private static @Nullable String argumentPath(
      final @Nullable Map<String, ?> args, final String argument) {
    Object value = args;
    final var keys = argument.split("\\.");
    for (var i = 0; i < keys.length; i++) {
      if (!(value instanceof final Map<?, ?> map)) {
        return null;
      }
      final var expected = keys[i];
      for (final var key : map.keySet()) {
        if (key instanceof String name
            && SecretReferenceProperties.normalizeExporterArgument(name).equals(expected)) {
          keys[i] = name;
        }
      }
      value = map.get(keys[i]);
    }
    return value == null ? null : String.join(".", keys);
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

  static void validate(
      final Check check, final Map<String, ?> args, final String name, final Duration timeout) {
    // Only the caller can restart the exporter. A check that outlives its timeout must not
    // overwrite a later rotation.
    final var validation =
        new FutureTask<Void>(
            () -> {
              check.check(args);
              return null;
            });
    Thread.ofVirtual().name("exporter-credential-check").start(validation);
    try {
      validation.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final InterruptedException e) {
      validation.cancel(true);
      Thread.currentThread().interrupt();
      throw new ClientRefreshException("Interrupted while checking %s".formatted(name), e);
    } catch (final TimeoutException e) {
      validation.cancel(true);
      throw new ClientRefreshException(
          "Checking %s didn't finish within %s".formatted(name, timeout), e);
    } catch (final ExecutionException e) {
      if (e.getCause() instanceof final VirtualMachineError fatal) {
        throw fatal;
      }
      throw new ClientRefreshException(
          "The new arguments of %s failed their check".formatted(name), e.getCause());
    }
  }

  /** Checks an exporter's new arguments against the service it connects to. */
  @FunctionalInterface
  public interface Check {

    /**
     * @throws Exception on validation failure. Use {@link
     *     io.camunda.secretstore.refresh.ClientCheckException} to distinguish rejected credentials
     *     from connectivity failures.
     */
    void check(Map<String, ?> args) throws Exception;
  }

  /** Restarts a tenant's exporter on every local partition. */
  @FunctionalInterface
  public interface Restart {

    /**
     * @return a future completed once each partition has closed the exporter's current instance
     */
    CompletableFuture<Void> restart(
        String physicalTenantId, String exporterId, Map<String, @Nullable Object> args);
  }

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
      validate(check, next, name(), CHECK_TIMEOUT);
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
