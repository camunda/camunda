/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import io.camunda.client.spring.properties.CamundaClientProperties;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The settings of a client that are printed, as the application uses them.
 *
 * @param printed the settings by path, with their value as printed
 * @param values the settings by path, with their value as the client has it, so that two clients
 *     can be told apart by a part of a value that is not printed
 */
@NullMarked
record ClientSettings(Map<String, String> printed, Map<String, @Nullable Object> values) {

  private static final String UNSET = "<unset>";

  /**
   * The durations of the client that its builder cuts to whole milliseconds, by their path. They
   * are printed as cut, so a connect timeout of half a millisecond is {@code 0ms}, which disables
   * it.
   */
  private static final Set<String> DURATIONS_CUT_TO_MILLIS =
      Set.of(
          "keep-alive",
          "connect-timeout",
          "message-time-to-live",
          "request-timeout",
          "request-timeout-offset",
          "worker.defaults.poll-interval");

  /**
   * The settings of the client that are printed. The authentication method is added to them, as it
   * is the one setting of the sections that are not printed that is.
   */
  static ClientSettings of(final CamundaClientProperties client, final MaskedNames maskedNames) {
    normalizePhysicalTenantId(client);
    final var values =
        new TreeMap<String, @Nullable Object>(SettingsWalker.walk(client, maskedNames).printed());
    cutDurationsToMillis(values);
    Optional.ofNullable(client.getAuth().getMethod())
        .ifPresent(method -> values.put("auth.method", method));
    return new ClientSettings(ValueRenderer.renderAll(values), values);
  }

  /**
   * The settings of this client that differ from the shared ones, as printed. A setting differs
   * when its value does, even if the difference is in a part that is not printed, such as the path
   * of an address. A shared setting that this client clears is {@code <unset>}.
   */
  Map<String, String> differencesFrom(final ClientSettings shared) {
    final var differences = new TreeMap<String, String>();
    printed.forEach(
        (setting, text) -> {
          if (!Objects.equals(values.get(setting), shared.values.get(setting))) {
            differences.put(setting, text);
          }
        });
    shared.printed.keySet().stream()
        .filter(setting -> !printed.containsKey(setting))
        .forEach(setting -> differences.put(setting, UNSET));
    return differences;
  }

  /**
   * Applies to the physical tenant id what the client resolver applies to the one of each named
   * client, so that it is printed as the application uses it: a blank one is not set, and any other
   * is trimmed.
   */
  private static void normalizePhysicalTenantId(final CamundaClientProperties client) {
    final var tenantId = client.getPhysicalTenantId();
    if (tenantId != null) {
      final var trimmed = tenantId.trim();
      client.setPhysicalTenantId(trimmed.isEmpty() ? null : trimmed);
    }
  }

  private static void cutDurationsToMillis(final Map<String, @Nullable Object> values) {
    for (final var name : DURATIONS_CUT_TO_MILLIS) {
      if (values.get(name) instanceof final Duration duration) {
        values.put(name, inWholeMillis(duration));
      }
    }
  }

  /**
   * The duration as the client builder uses it, cut to whole milliseconds. A duration too long for
   * that is left as it is, as the client rejects it when it starts.
   */
  private static Duration inWholeMillis(final Duration duration) {
    try {
      return Duration.ofMillis(duration.toMillis());
    } catch (final ArithmeticException tooLong) {
      return duration;
    }
  }
}
