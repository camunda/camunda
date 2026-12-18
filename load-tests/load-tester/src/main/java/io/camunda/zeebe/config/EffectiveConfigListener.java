/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;

/**
 * Logs the effective load tester and client configuration as one line at startup, so that it can be
 * compared across load test runs.
 *
 * <p>The line lists every property under {@code camunda.client}, {@code camunda.clients} and {@code
 * load-tester}, with the value the application resolves, so nothing has to be added here when a
 * property is. Values of the {@code auth}, {@code mtls} and {@code cluster-variables} settings and
 * of properties named like a secret are masked, user info, query and fragment are removed from
 * addresses and line breaks are replaced.
 *
 * <p>It runs when the application is prepared, before any bean is created: the starter and the
 * worker wait for the cluster while their beans are created, so a later event would never be
 * published for an application that cannot connect.
 */
@NullMarked
public class EffectiveConfigListener implements ApplicationListener<ApplicationPreparedEvent> {

  private static final Logger LOGGER = LoggerFactory.getLogger(EffectiveConfigListener.class);

  private static final List<String> PREFIXES = List.of("camundaclient", "loadtester");
  private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^a-z0-9]");
  private static final Pattern SECRET =
      Pattern.compile(
          "password|passphrase|secret|token|credential|private[-_.]?key|api[-_.]?key"
              + "|(^|[._-])(auth|mtls)([._-]|$)|cluster[-_.]?variables",
          Pattern.CASE_INSENSITIVE);
  private static final String SCHEME_SEPARATOR = "://";
  private static final Pattern QUERY_AND_FRAGMENT = Pattern.compile("[?#].*$", Pattern.DOTALL);
  private static final Pattern LINE_BREAK = Pattern.compile("\\R");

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
    return configuredKeys(environment).stream()
        .map(key -> key + "=" + printable(environment, key))
        .collect(Collectors.joining(", "));
  }

  private static Collection<String> configuredKeys(final ConfigurableEnvironment environment) {
    final var keysByName = new TreeMap<String, String>();
    for (final var source : environment.getPropertySources()) {
      if (source instanceof final EnumerablePropertySource<?> enumerable) {
        Arrays.stream(enumerable.getPropertyNames())
            .forEach(
                key -> {
                  final var name = normalized(key);
                  if (PREFIXES.stream().anyMatch(name::startsWith)) {
                    keysByName.merge(
                        name, key, (known, other) -> known.contains(".") ? known : other);
                  }
                });
      }
    }
    return keysByName.values();
  }

  private static String normalized(final String key) {
    return NOT_ALPHANUMERIC.matcher(key.toLowerCase(Locale.ROOT)).replaceAll("");
  }

  private static String printable(final ConfigurableEnvironment environment, final String key) {
    if (SECRET.matcher(key).find()) {
      return "****";
    }
    final var value = String.valueOf(environment.getProperty(key));
    return LINE_BREAK.matcher(withoutCredentials(value)).replaceAll(" ");
  }

  private static String withoutCredentials(final String value) {
    final var addressStart = value.indexOf(SCHEME_SEPARATOR);
    if (addressStart < 0) {
      return value;
    }
    final var authorityStart = addressStart + SCHEME_SEPARATOR.length();
    final var userInfoEnd = value.lastIndexOf('@');
    final var rest = value.substring(Math.max(authorityStart, userInfoEnd + 1));
    return value.substring(0, authorityStart) + QUERY_AND_FRAGMENT.matcher(rest).replaceFirst("");
  }
}
