/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.MultiCamundaClientPropertiesResolver;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

/**
 * Logs the effective load tester and client configuration as one line at startup, so that it can be
 * compared across load test runs.
 *
 * <p>The settings are not looked up by name in the environment: the properties of the load tester
 * and of the client are bound the way the application binds them, and every setting of the bound
 * objects is printed. A new setting therefore needs no change here, and every spelling of it, its
 * legacy names, environment variables and placeholders give the value the application uses, under
 * its name in kebab case. The settings of a named client under {@code camunda.clients.<name>} are
 * printed when they differ from the shared {@code camunda.client} ones.
 *
 * <p>{@link SettingsWalker} decides which settings are printed, so that a credential is never
 * printed because it was not recognised, and {@link ValueRenderer} how their values are printed.
 *
 * <p>In the starter, the settings of {@code load-tester.worker} are not printed, and in the worker
 * those of {@code load-tester.starter}, as the other side does not read them.
 *
 * <p>It runs when the application is prepared, before any bean is created: the starter and the
 * worker wait for the cluster while their beans are created, so a later event would never be
 * published for an application that cannot connect.
 */
@NullMarked
public class EffectiveConfigListener implements ApplicationListener<ApplicationPreparedEvent> {

  private static final Logger LOGGER = LoggerFactory.getLogger(EffectiveConfigListener.class);

  private static final String LOAD_TESTER = "load-tester";
  private static final String CLIENT = "camunda.client";
  private static final String CLIENTS = "camunda.clients";
  private static final String STARTER = "starter";
  private static final String WORKER = "worker";
  private static final String ENTRY_SEPARATOR = ", ";

  /**
   * The durations of the load tester that it cuts to whole milliseconds where it schedules with
   * them, by their path below {@code load-tester}. The rate duration and the timeouts of the
   * starter and of the Optimize requests are used with their full duration.
   */
  private static final Set<String> DURATIONS_CUT_TO_MILLIS =
      Set.of(
          "monitor-data-availability-interval",
          "worker.completion-delay",
          "optimize.initial-delay",
          "optimize.evaluation-interval");

  /**
   * Logs the effective configuration. A configuration that cannot be described does not stop the
   * application: it is logged as a warning with the type of the error only, as the message of the
   * error could hold the value of a setting.
   */
  @Override
  public void onApplicationEvent(final ApplicationPreparedEvent event) {
    try {
      log(describe(event.getApplicationContext().getEnvironment()));
    } catch (final Exception e) {
      logFailure(e.getClass().getName());
    }
  }

  /** Logs that the configuration could not be described, and of which type the error was. */
  void logFailure(final String errorType) {
    LOGGER.warn("Could not describe the effective configuration: {}", errorType);
  }

  /** Logs the description as the one line that holds the configuration. */
  void log(final String description) {
    LOGGER.info("Effective config: {}", description);
  }

  /**
   * Describes the configuration of the environment as {@code key=value} entries, sorted by key and
   * separated by a comma. The keys of the load tester start with {@code load-tester.}, those of the
   * shared client with {@code camunda.client.} and those of a named client with {@code
   * camunda.clients.<name>.}.
   *
   * @param environment the environment of the application that is prepared
   * @return the entries on one line, without any line break
   */
  static String describe(final ConfigurableEnvironment environment) {
    final var binder = Binder.get(environment);
    final var entries = new TreeMap<String, String>();
    describeLoadTester(environment, binder, entries);
    describeClients(environment, binder, entries);
    return entries.entrySet().stream()
        .map(entry -> entry.getKey() + "=" + maskedWhenItHoldsTheEntrySeparator(entry.getValue()))
        .collect(Collectors.joining(ENTRY_SEPARATOR));
  }

  private static void describeLoadTester(
      final ConfigurableEnvironment environment,
      final Binder binder,
      final Map<String, String> entries) {
    final var loadTester = new LoadTesterProperties();
    binder.bind(LOAD_TESTER, Bindable.ofInstance(loadTester));
    final var isRead = settingsReadBy(environment);
    final var values =
        new TreeMap<String, @Nullable Object>(SettingsWalker.walk(loadTester).printed());
    WholeMillis.cutDurations(values, DURATIONS_CUT_TO_MILLIS::contains);
    ValueRenderer.renderAll(values)
        .forEach(
            (name, value) -> {
              if (isRead.test(name)) {
                entries.put(LOAD_TESTER + "." + name, value);
              }
            });
  }

  /** The settings of the load tester that the application reads, by profile. */
  private static Predicate<String> settingsReadBy(final ConfigurableEnvironment environment) {
    final var starter = environment.acceptsProfiles(Profiles.of(STARTER));
    final var worker = environment.acceptsProfiles(Profiles.of(WORKER));
    if (starter && !worker) {
      return name -> !name.startsWith(WORKER + ".");
    }
    if (worker && !starter) {
      return name -> !name.startsWith(STARTER + ".");
    }
    return name -> true;
  }

  private static void describeClients(
      final ConfigurableEnvironment environment,
      final Binder binder,
      final Map<String, String> entries) {
    final var client = new CamundaClientProperties();
    binder.bind(CLIENT, Bindable.ofInstance(client));
    final var maskedNames = new MaskedNames();
    final var shared = ClientSettings.of(client, maskedNames);
    shared.printed().forEach((name, value) -> entries.put(CLIENT + "." + name, value));
    describeNamedClients(environment, binder, shared, maskedNames, entries);
  }

  /**
   * The settings of the named clients that differ from the shared ones, and which of them is the
   * primary one. A client that is configured without a name is not named.
   */
  private static void describeNamedClients(
      final ConfigurableEnvironment environment,
      final Binder binder,
      final ClientSettings shared,
      final MaskedNames maskedNames,
      final Map<String, String> entries) {
    if (!binder.bind(CLIENTS, Bindable.mapOf(String.class, Object.class)).isBound()) {
      return;
    }
    final var clients = MultiCamundaClientPropertiesResolver.resolve(environment);
    final var primary = clients.getPrimaryClientName().orElse(null);
    new TreeMap<>(clients.getClients())
        .forEach(
            (name, properties) -> {
              final var prefix = CLIENTS + "." + name + ".";
              entries.put(prefix + "primary", String.valueOf(name.equals(primary)));
              ClientSettings.of(properties, maskedNames)
                  .differencesFrom(shared)
                  .forEach((setting, text) -> entries.put(prefix + setting, text));
            });
  }

  private static String maskedWhenItHoldsTheEntrySeparator(final String value) {
    return value.contains(ENTRY_SEPARATOR) ? ValueRenderer.MASKED : value;
  }
}
