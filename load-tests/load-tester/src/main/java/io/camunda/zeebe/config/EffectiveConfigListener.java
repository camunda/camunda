/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

/**
 * Logs the effective load tester and client configuration as one line at startup, so that it can be
 * compared across load test runs.
 *
 * <p>Only the settings listed in {@link #CLIENT_SETTINGS} and {@link #LOAD_TESTER_SETTINGS} are
 * read. Each is resolved by name with Spring's binder, so every spelling of it (kebab case, camel
 * case, environment variable, placeholders) gives the value the application uses, and a setting
 * that is not listed, like every credential setting of the client, is never read. A setting that is
 * not set does not appear. The value of an address setting is printed as scheme, host and port, and
 * any other value only when it is plain text, so no value can put a line break in the log. A
 * credential written into a listed setting is printed like any other value.
 *
 * <p>In the starter, {@code load-tester.starter.max-in-flight-requests} is added, as it is derived
 * from other settings and so never configured.
 *
 * <p>It runs when the application is prepared, before any bean is created: the starter and the
 * worker wait for the cluster while their beans are created, so a later event would never be
 * published for an application that cannot connect.
 */
@NullMarked
public class EffectiveConfigListener implements ApplicationListener<ApplicationPreparedEvent> {

  /** Settings of a client, relative to {@code camunda.client} or {@code camunda.clients.<name>}. */
  static final List<Setting> CLIENT_SETTINGS =
      List.of(
          text("enabled"),
          text("primary"),
          text("mode"),
          text("prefer-rest-over-grpc"),
          address("rest-address"),
          address("grpc-address"),
          text("max-http-connections"),
          text("use-client-side-load-balancing"),
          text("execution-threads"),
          text("request-timeout"),
          text("request-timeout-offset"),
          text("message-time-to-live"),
          text("max-message-size"),
          text("max-metadata-size"),
          text("override-authority"),
          text("prefix-physical-tenant-path"),
          text("keep-alive"),
          text("connect-timeout"),
          text("tenant-id"),
          text("physical-tenant-id"),
          text("auth.method"),
          text("worker.defaults.type"),
          text("worker.defaults.name"),
          text("worker.defaults.enabled"),
          text("worker.defaults.timeout"),
          text("worker.defaults.max-jobs-active"),
          text("worker.defaults.request-timeout"),
          text("worker.defaults.poll-interval"),
          text("worker.defaults.auto-complete"),
          text("worker.defaults.stream-enabled"),
          text("worker.defaults.stream-timeout"),
          text("worker.defaults.stream-inactivity-timeout"),
          text("worker.defaults.max-retries"),
          text("worker.defaults.retry-backoff"),
          text("worker.defaults.with-lease"),
          text("worker.defaults.force-fetch-all-variables"),
          text("worker.defaults.tenant-filter"),
          list("worker.defaults.tenant-ids"),
          list("worker.defaults.fetch-variables"));

  /** Settings of the load tester, relative to {@code load-tester}. */
  static final List<Setting> LOAD_TESTER_SETTINGS =
      List.of(
          text("monitor-data-availability"),
          text("monitor-data-availability-interval"),
          text("monitor-data-availability-sampling-percentage"),
          text("perform-read-benchmarks"),
          text("disabled-queries"),
          text("starter.process-id"),
          text("starter.rate"),
          text("starter.rate-duration"),
          text("starter.threads"),
          text("starter.bpmn-xml-path"),
          list("starter.extra-bpmn-models"),
          text("starter.business-key"),
          text("starter.payload-path"),
          text("starter.with-results"),
          text("starter.with-results-timeout"),
          text("starter.duration-limit"),
          text("starter.start-via-message"),
          text("starter.msg-name"),
          text("starter.workload-model"),
          text("worker.completion-delay"),
          text("worker.payload-path"),
          text("worker.send-message"),
          text("worker.message-name"),
          text("worker.correlation-key-variable-name"),
          text("optimize.report-evaluation-enabled"),
          address("optimize.base-url"),
          address("optimize.keycloak-url"),
          text("optimize.realm"),
          text("optimize.process-definition-key"),
          text("optimize.evaluation-interval"),
          text("optimize.initial-delay"),
          text("optimize.request-timeout"));

  private static final Logger LOGGER = LoggerFactory.getLogger(EffectiveConfigListener.class);

  private static final String CLIENT = "camunda.client";
  private static final String CLIENTS = "camunda.clients";
  private static final String LOAD_TESTER = "load-tester";
  private static final String STARTER_PREFIX = "load-tester.starter";
  private static final String STARTER_PROFILE = "starter";
  private static final String EXTRA_BPMN_MODELS = STARTER_PREFIX + ".extra-bpmn-models";
  private static final Bindable<String> TEXT = Bindable.of(String.class);
  private static final Bindable<List<String>> TEXTS = Bindable.listOf(String.class);
  private static final Pattern CLIENT_NAME = Pattern.compile("[a-z0-9-]+");
  private static final Pattern PLAIN = Pattern.compile("[\\p{L}\\p{N} ._/,-]*");
  private static final int MAX_PORT = 65_535;
  private static final String MASKED = "****";

  @Override
  public void onApplicationEvent(final ApplicationPreparedEvent event) {
    try {
      log(describe(event.getApplicationContext().getEnvironment()));
    } catch (final Exception e) {
      logFailure(e.getClass().getName());
    }
  }

  void logFailure(final String errorType) {
    LOGGER.warn("Could not describe the effective configuration: {}", errorType);
  }

  void log(final String description) {
    LOGGER.info("Effective config: {}", description);
  }

  static String describe(final ConfigurableEnvironment environment) {
    final var binder = Binder.get(environment);
    final var entries = new TreeMap<String, String>();
    clientPrefixes(environment)
        .forEach(prefix -> entries.putAll(valuesOf(binder, prefix, CLIENT_SETTINGS)));
    entries.putAll(valuesOf(binder, LOAD_TESTER, LOAD_TESTER_SETTINGS));
    if (entries.getOrDefault(EXTRA_BPMN_MODELS, "").isEmpty()) {
      extraBpmnModelsOfVariables(environment)
          .ifPresent(models -> entries.put(EXTRA_BPMN_MODELS, models));
    }
    if (environment.acceptsProfiles(Profiles.of(STARTER_PROFILE))) {
      maxInFlightRequests(binder)
          .ifPresent(value -> entries.put(STARTER_PREFIX + ".max-in-flight-requests", value));
    }
    return entries.entrySet().stream()
        .map(entry -> entry.getKey() + "=" + entry.getValue())
        .collect(Collectors.joining(", "));
  }

  private static Setting text(final String name) {
    return new Setting(name, Kind.TEXT);
  }

  private static Setting address(final String name) {
    return new Setting(name, Kind.ADDRESS);
  }

  private static Setting list(final String name) {
    return new Setting(name, Kind.LIST);
  }

  private static List<String> clientPrefixes(final ConfigurableEnvironment environment) {
    final var clients = ConfigurationPropertyName.of(CLIENTS);
    final var names = new TreeSet<String>();
    for (final var source : ConfigurationPropertySources.get(environment)) {
      if (source instanceof final IterableConfigurationPropertySource iterable) {
        iterable.stream()
            .filter(clients::isAncestorOf)
            .map(name -> name.getElement(2, Form.ORIGINAL))
            .filter(name -> CLIENT_NAME.matcher(name).matches())
            .forEach(names::add);
      }
    }
    final var prefixes = new ArrayList<String>();
    prefixes.add(CLIENT);
    names.forEach(name -> prefixes.add(CLIENTS + "." + name));
    return prefixes;
  }

  private static Map<String, String> valuesOf(
      final Binder binder, final String prefix, final List<Setting> settings) {
    final var values = new TreeMap<String, String>();
    for (final var setting : settings) {
      final var name = prefix + "." + setting.name();
      value(binder, name, setting.kind())
          .ifPresent(value -> values.put(name, printable(setting, value)));
    }
    return values;
  }

  private static Optional<String> value(final Binder binder, final String name, final Kind kind) {
    try {
      if (kind == Kind.LIST) {
        final var entries = binder.bind(name, TEXTS);
        return entries.isBound() ? Optional.of(joined(entries.get())) : Optional.empty();
      }
      final var text = binder.bind(name, TEXT);
      return text.isBound() ? Optional.of(text.get()) : Optional.empty();
    } catch (final RuntimeException e) {
      return Optional.of(MASKED);
    }
  }

  private static String joined(final List<String> entries) {
    return entries.stream().anyMatch(entry -> entry.contains(","))
        ? MASKED
        : String.join(",", entries);
  }

  private static String printable(final Setting setting, final String value) {
    if (setting.kind() == Kind.ADDRESS) {
      return addressWithoutCredentials(value);
    }
    return plain(value);
  }

  private static String plain(final String value) {
    return PLAIN.matcher(value).matches() ? value : MASKED;
  }

  private static Optional<String> extraBpmnModelsOfVariables(
      final ConfigurableEnvironment environment) {
    final var models =
        StarterProperties.extraBpmnModelsOfVariables(
            name -> Objects.toString(environment.getSystemEnvironment().get(name), null));
    return models.isEmpty() ? Optional.empty() : Optional.of(plain(joined(models)));
  }

  private static Optional<String> maxInFlightRequests(final Binder binder) {
    try {
      final var starter =
          binder.bind(STARTER_PREFIX, StarterProperties.class).orElseGet(StarterProperties::new);
      return Optional.of(String.valueOf(starter.getMaxInFlightRequests()));
    } catch (final RuntimeException ignored) {
      return Optional.empty();
    }
  }

  private static String addressWithoutCredentials(final String value) {
    try {
      final var uri = new URI(value.strip());
      final var userInfoSeparators = uri.getRawUserInfo() == null ? 0 : 1;
      final var misplacedAtSign = value.chars().filter(c -> c == '@').count() != userInfoSeparators;
      final var validPort = uri.getPort() <= MAX_PORT;
      if (!misplacedAtSign && validPort && uri.getScheme() != null && uri.getHost() != null) {
        final var port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
        final var path = Objects.requireNonNullElse(uri.getRawPath(), "");
        return uri.getScheme()
            + "://"
            + uri.getHost()
            + port
            + (path.isEmpty() || path.equals("/") ? path : "/" + MASKED);
      }
    } catch (final URISyntaxException ignored) {
      return MASKED;
    }
    return MASKED;
  }

  /** A setting whose value is printed, named relative to its prefix. */
  record Setting(String name, Kind kind) {}

  /** How a setting is bound and printed, as the type it has in the application. */
  enum Kind {
    TEXT,
    ADDRESS,
    LIST
  }
}
