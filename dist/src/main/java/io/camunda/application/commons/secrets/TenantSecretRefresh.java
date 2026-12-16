/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.application.commons.secrets.ConfigurationSecretRefreshReport.Failure;
import io.camunda.application.commons.secrets.ConfigurationSecretRefreshReport.Reason;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.secretstore.refresh.RefreshableClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the secret references of one physical tenant again, and passes changed values on to the
 * clients that use them. A value or a file that can't be read keeps its current value or content,
 * and the next read is brought forward with exponential backoff. Values that a client failed to
 * take are tried on it again with exponential backoff too, unless they change.
 *
 * <p>Not thread-safe: {@link #run} must not be called concurrently.
 */
final class TenantSecretRefresh {

  static final Duration INITIAL_BACKOFF = Duration.ofSeconds(10);
  static final Duration MAX_REJECTED_BACKOFF = Duration.ofHours(1);
  static final String STARTUP = "startup";

  private static final Logger LOG = LoggerFactory.getLogger(TenantSecretRefresh.class);

  private final String physicalTenantId;
  private final Duration interval;
  private final List<Source> sources;
  private final Map<String, ConfigurationSecretReference> references = new HashMap<>();
  private final Supplier<Map<RefreshableClient, Map<Path, String>>> clients;
  private final ConfigurationSecretRefreshReport report;

  private final Map<String, String> onStartup = new HashMap<>();
  private final Map<String, String> latest = new HashMap<>();
  private final Map<RefreshableClient, Applied> applied = new HashMap<>();
  private final Map<RefreshableClient, Rejected> rejected = new HashMap<>();
  private final Map<String, String> reported = new HashMap<>();
  private Duration backoff = Duration.ZERO;
  private boolean fileReadFailed;

  /**
   * @param sources the stores the tenant reads its references from, with the references read from
   *     each
   * @param configuration the tenant's resolved configuration, which its clients were built from
   * @param clients the tenant's clients, with the hash of each file they read when they registered
   */
  TenantSecretRefresh(
      final String physicalTenantId,
      final Duration interval,
      final List<Source> sources,
      final Object configuration,
      final Supplier<Map<RefreshableClient, Map<Path, String>>> clients,
      final ConfigurationSecretRefreshReport report) {
    this.physicalTenantId = physicalTenantId;
    this.interval = interval;
    this.sources = List.copyOf(sources);
    this.clients = clients;
    this.report = report;
    sources.forEach(source -> references.putAll(source.references()));
    ConfigurationValues.walk(
        configuration,
        (property, field, value) -> {
          if (references.containsKey(property)) {
            onStartup.put(property, value);
            latest.put(property, value);
            reported.put(property, value);
          }
          return value;
        });
  }

  /**
   * Reads every reference, and refreshes the clients whose values changed.
   *
   * @param started when this run started, which the next run is timed from
   * @return how long to wait until the next run, which is no later than the next retry of values a
   *     client rejected
   */
  Duration run(final Instant started) {
    fileReadFailed = false;
    final var unread = read();
    final var registered = clients.get();
    applied.keySet().retainAll(registered.keySet());
    rejected.keySet().retainAll(registered.keySet());
    final Set<String> clientProperties = new HashSet<>();
    final Set<Failure> failures = new HashSet<>();
    for (final var entry : registered.entrySet()) {
      if (Thread.currentThread().isInterrupted()) {
        return interval;
      }
      final var client = entry.getKey();
      try {
        final var properties = client.properties();
        clientProperties.addAll(properties);
        properties.forEach(property -> addUnread(unread, property, client.name(), failures));
        refresh(client, entry.getValue(), started, failures);
      } catch (final VirtualMachineError e) {
        throw e;
      } catch (final Throwable e) {
        LOG.warn(
            "Physical tenant '{}' failed to refresh its {} client",
            physicalTenantId,
            client.name(),
            e);
      }
    }
    unread.keySet().stream()
        .filter(property -> !clientProperties.contains(property))
        .forEach(property -> addUnread(unread, property, STARTUP, failures));
    reportChangesNoClientTakes(clientProperties);
    report.failing(physicalTenantId, failures);

    if (unread.isEmpty() && !fileReadFailed) {
      backoff = Duration.ZERO;
      return untilNextRetry(interval, started);
    }
    backoff = backoff.isZero() ? INITIAL_BACKOFF : backoff.multipliedBy(2);
    if (backoff.compareTo(interval) > 0) {
      backoff = interval;
    }
    return untilNextRetry(backoff, started);
  }

  /**
   * Brings the next run forward to the next retry of values a client rejected, if it's due sooner.
   */
  private Duration untilNextRetry(final Duration next, final Instant started) {
    return rejected.values().stream()
        .map(retry -> Duration.between(started, retry.retryAt()))
        .filter(Duration::isPositive)
        .filter(untilRetry -> untilRetry.compareTo(next) < 0)
        .min(Duration::compareTo)
        .orElse(next);
  }

  private void addUnread(
      final Map<String, Reason> unread,
      final String property,
      final String client,
      final Set<Failure> failures) {
    final var reason = unread.get(property);
    final var reference = references.get(property);
    if (reason != null && reference != null) {
      failures.add(new Failure(reference.toString(), client, reason));
    }
  }

  /**
   * Reads every reference, and returns the reason for each property whose reference couldn't be
   * read.
   */
  private Map<String, Reason> read() {
    final Map<String, Reason> unread = new HashMap<>();
    sources.forEach(source -> read(source, unread));
    return unread;
  }

  private void read(final Source source, final Map<String, Reason> unread) {
    final Map<String, Set<String>> propertiesByName = new TreeMap<>();
    source
        .references()
        .forEach(
            (property, reference) ->
                propertiesByName
                    .computeIfAbsent(reference.name(), name -> new TreeSet<>())
                    .add(property));
    final Set<String> names = propertiesByName.keySet();
    if (names.isEmpty()) {
      return;
    }
    final var store = source.store().get();
    if (store.isEmpty()) {
      LOG.warn(
          "Physical tenant '{}' can't read {} without {}; keeping their current values",
          physicalTenantId,
          describe(propertiesByName),
          source.description());
      source
          .references()
          .keySet()
          .forEach(property -> unread.put(property, Reason.STORE_UNREACHABLE));
      return;
    }
    final Map<String, ?> results;
    try {
      results = store.get().resolve(names);
    } catch (final VirtualMachineError e) {
      throw e;
    } catch (final Throwable e) {
      if (Thread.currentThread().isInterrupted()) {
        return;
      }
      LOG.warn(
          "Physical tenant '{}' failed to read {} from {}; keeping their current values",
          physicalTenantId,
          describe(propertiesByName),
          source.description(),
          e);
      source
          .references()
          .keySet()
          .forEach(property -> unread.put(property, Reason.STORE_UNREACHABLE));
      return;
    }
    final Map<String, String> values = new HashMap<>();
    for (final var entry : propertiesByName.entrySet()) {
      final var name = entry.getKey();
      switch (results.get(name)) {
        case final Resolved resolved when resolved.value().isBlank() -> {
          entry.getValue().forEach(property -> unread.put(property, Reason.BLANK));
          LOG.warn(
              "Physical tenant '{}' read a blank value for {} from {}; keeping its current value",
              physicalTenantId,
              describe(name, entry.getValue()),
              source.description());
        }
        case final Resolved resolved -> values.put(name, resolved.value());
        case final Failed failure -> {
          entry.getValue().forEach(property -> unread.put(property, reasonOf(failure.code())));
          LOG.warn(
              "Physical tenant '{}' failed to read {} from {} ({}); keeping its current value",
              physicalTenantId,
              describe(name, entry.getValue()),
              source.description(),
              failure.code());
        }
        case null, default -> {
          entry.getValue().forEach(property -> unread.put(property, Reason.UNREADABLE));
          LOG.warn(
              "Physical tenant '{}' got no value for {} from {}; keeping its current value",
              physicalTenantId,
              describe(name, entry.getValue()),
              source.description());
        }
      }
    }
    propertiesByName.forEach(
        (name, properties) -> {
          final var value = values.get(name);
          if (value != null) {
            properties.forEach(property -> latest.put(property, value));
          }
        });
  }

  private static Reason reasonOf(final SecretErrorCode code) {
    return switch (code) {
      case NOT_FOUND -> Reason.NOT_FOUND;
      case ACCESS_DENIED -> Reason.ACCESS_DENIED;
      case INVALID_REF, UNREADABLE -> Reason.UNREADABLE;
    };
  }

  private static List<String> describe(final Map<String, Set<String>> propertiesByName) {
    return propertiesByName.entrySet().stream()
        .map(entry -> describe(entry.getKey(), entry.getValue()))
        .toList();
  }

  /** Names a reference and the properties that hold it, such as {@code secret:x for [a.b]}. */
  private static String describe(final String name, final Set<String> properties) {
    return "%s for %s".formatted(new ConfigurationSecretReference(name), properties);
  }

  private void refresh(
      final RefreshableClient client,
      final Map<Path, String> filesOnRegistration,
      final Instant started,
      final Set<Failure> failures) {
    final var current =
        applied.computeIfAbsent(client, c -> new Applied(builtWith(c), filesOnRegistration));
    final var wanted = new Applied(values(client), hashes(client, current.files(), failures));
    final var previous = rejected.get(client);
    if (current.equals(wanted) && previous == null) {
      return;
    }
    // A failed refresh may have updated only some transports or timed out mid-restart.
    // Reconcile even a rollback to the last confirmed values until the client accepts it.
    final var changed = changes(current, wanted);
    if (previous != null && changed.isEmpty()) {
      changed.putAll(previous.changes());
    }
    final var repeated = previous != null && previous.values().equals(wanted) ? previous : null;
    if (repeated != null && started.isBefore(repeated.retryAt())) {
      changed
          .values()
          .forEach(subject -> failures.add(new Failure(subject, client.name(), repeated.reason())));
      return;
    }
    try {
      client.refresh(wanted.values());
      applied.put(client, wanted);
      rejected.remove(client);
      changed.values().forEach(subject -> report.applied(physicalTenantId, subject));
      LOG.info(
          "Physical tenant '{}' applied a change of {} to its {} client",
          physicalTenantId,
          changed.keySet(),
          client.name());
    } catch (final VirtualMachineError e) {
      throw e;
    } catch (final Throwable e) {
      if (Thread.currentThread().isInterrupted() || !clients.get().containsKey(client)) {
        return;
      }
      final var reason = reasonOf(e);
      LOG.warn(
          "Physical tenant '{}' failed to apply a change of {} to its {} client ({})",
          physicalTenantId,
          changed.keySet(),
          client.name(),
          describe(reason),
          e);
      changed
          .values()
          .forEach(subject -> failures.add(new Failure(subject, client.name(), reason)));
      final var delay = repeated != null ? nextRejectedDelay(repeated.delay()) : interval;
      rejected.put(client, new Rejected(wanted, changed, reason, delay, started.plus(delay)));
    }
  }

  private static Reason reasonOf(final Throwable failure) {
    if (!(failure instanceof final ClientRefreshException refresh)) {
      return Reason.REJECTED_BY_CHECK;
    }
    return switch (refresh.outcome()) {
      case AUTHENTICATION_FAILED -> Reason.AUTHENTICATION_FAILED;
      case UNREACHABLE -> Reason.SERVICE_UNREACHABLE;
      case FAILED -> Reason.REJECTED_BY_CHECK;
    };
  }

  private static String describe(final Reason reason) {
    return switch (reason) {
      case AUTHENTICATION_FAILED -> "the service rejected the new credentials";
      case SERVICE_UNREACHABLE -> "the service couldn't be reached";
      default -> "the new client couldn't be built or failed its check";
    };
  }

  private Duration nextRejectedDelay(final Duration delay) {
    final var longest =
        MAX_REJECTED_BACKOFF.compareTo(interval) > 0 ? MAX_REJECTED_BACKOFF : interval;
    final var next = delay.multipliedBy(2);
    return next.compareTo(longest) > 0 ? longest : next;
  }

  /** The values a client was built with on startup, of its properties that refer to a secret. */
  private Map<String, String> builtWith(final RefreshableClient client) {
    return valuesOf(client, onStartup);
  }

  /** The latest values of a client's properties that refer to a secret. */
  private Map<String, String> values(final RefreshableClient client) {
    return valuesOf(client, latest);
  }

  private static Map<String, String> valuesOf(
      final RefreshableClient client, final Map<String, String> byProperty) {
    final Map<String, String> values = new LinkedHashMap<>();
    for (final var property : client.properties()) {
      final var value = byProperty.get(property);
      if (value != null) {
        values.put(property, value);
      }
    }
    return values;
  }

  /**
   * Maps a description of each changed value for logs, such as {@code secret:x for a.b}, to the
   * reference or the file that changed.
   */
  private Map<String, String> changes(final Applied current, final Applied wanted) {
    final Map<String, String> changed = new TreeMap<>();
    wanted
        .values()
        .forEach(
            (property, value) -> {
              if (!value.equals(current.values().get(property))) {
                final var reference = references.get(property);
                if (reference != null) {
                  changed.put("%s for %s".formatted(reference, property), reference.toString());
                } else {
                  changed.put(property, property);
                }
              }
            });
    wanted
        .files()
        .forEach(
            (file, hash) -> {
              if (!hash.equals(current.files().get(file))) {
                changed.put(file.toString(), file.toString());
              }
            });
    return changed;
  }

  /**
   * Logs the changes read since the last run of the properties that no client takes. A change of a
   * property that a client takes was logged when the client took it or failed to.
   */
  private void reportChangesNoClientTakes(final Set<String> clientProperties) {
    final Map<String, ConfigurationSecretReference> changed = new TreeMap<>();
    references.forEach(
        (property, reference) -> {
          final var read = reported.get(property);
          final var now = latest.get(property);
          if (now == null || now.equals(read)) {
            return;
          }
          reported.put(property, now);
          if (!clientProperties.contains(property)) {
            changed.put(property, reference);
          }
        });
    changed.forEach(
        (property, reference) ->
            LOG.info(
                "Physical tenant '{}' read a change of {} for {}, which no client takes while running",
                physicalTenantId,
                reference,
                property));
  }

  private Map<Path, String> hashes(
      final RefreshableClient client,
      final Map<Path, String> previous,
      final Set<Failure> failures) {
    return FileHashes.of(
        client.files(),
        previous,
        (file, e) -> {
          fileReadFailed = true;
          failures.add(new Failure(file.toString(), client.name(), Reason.UNREADABLE));
          LOG.warn(
              "Physical tenant '{}' failed to read {} for its {} client; keeping its current content",
              physicalTenantId,
              file,
              client.name(),
              e);
        });
  }

  /**
   * A store the tenant reads references from.
   *
   * @param description the store in logs, such as {@code its configuration secrets store}
   * @param references the references read from the store, by property
   */
  record Source(
      String description,
      Supplier<Optional<SecretStore>> store,
      Map<String, ConfigurationSecretReference> references) {}

  private record Applied(Map<String, String> values, Map<Path, String> files) {}

  private record Rejected(
      Applied values,
      Map<String, String> changes,
      Reason reason,
      Duration delay,
      Instant retryAt) {}
}
