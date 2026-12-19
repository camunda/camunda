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
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Profiles;

/**
 * Logs the effective load tester and client configuration as one line at startup, so that it can be
 * compared across load test runs.
 *
 * <p>The line lists every property under {@code camunda.client}, {@code camunda.clients} and {@code
 * load-tester}, with the value the application resolves, so nothing has to be added here when a
 * property is. Values of the {@code auth}, {@code mtls} and {@code cluster-variables} settings and
 * of properties named like a secret are masked. Any other value is printed as it is only when it
 * consists of plain text. An address, which is any value of a setting named like one, is printed
 * without user info, path, query and fragment, and a value that is neither is masked, so a
 * credential cannot reach the log through the syntax of a value. In the starter, {@code
 * load-tester.starter.max-in-flight-requests} is added, as it is derived from other properties and
 * so never configured.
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
  private static final Pattern IGNORED_IN_NAMES = Pattern.compile("[^A-Za-z0-9.]");
  private static final String NAME_BOUNDARIES = ".[-_";
  private static final Pattern SECRET =
      Pattern.compile(
          "password|passphrase|secret|token|credential|private[-_.]?key|api[-_.]?key"
              + "|(^|[._\\[\\]-])(auth|mtls)([._\\[\\]-]|$)|cluster[-_.]?variables",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern ADDRESS_SETTING =
      Pattern.compile("(address|url|uri|endpoint)s?([._\\[\\]-]|$)", Pattern.CASE_INSENSITIVE);
  private static final Pattern PLAIN = Pattern.compile("[\\p{L}\\p{N} ._:/,+*-]*");
  private static final Pattern UNSAFE_IN_NAMES = Pattern.compile("[\\p{C}\\p{Zl}\\p{Zp}]");
  private static final Pattern ADDRESS_LIKE =
      Pattern.compile("^\\s*(//|[A-Za-z][A-Za-z0-9+.-]*:)|://");
  private static final String STARTER_PROFILE = "starter";
  private static final String STARTER_PREFIX = "load-tester.starter";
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
    final var entries =
        configuredKeys(environment).stream()
            .map(key -> entry(environment, key))
            .distinct()
            .collect(Collectors.toCollection(ArrayList<String>::new));
    if (environment.acceptsProfiles(Profiles.of(STARTER_PROFILE))) {
      maxInFlightRequests(environment).ifPresent(entries::add);
    }
    return String.join(", ", entries);
  }

  private static Optional<String> maxInFlightRequests(final ConfigurableEnvironment environment) {
    try {
      final var starter =
          Binder.get(environment)
              .bind(STARTER_PREFIX, StarterProperties.class)
              .orElseGet(StarterProperties::new);
      return Optional.of(
          STARTER_PREFIX + ".max-in-flight-requests=" + starter.getMaxInFlightRequests());
    } catch (final BindException ignored) {
      return Optional.empty();
    }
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

  private static boolean isSecret(final String key) {
    return nameMatches(SECRET, key);
  }

  private static boolean isAddressSetting(final String key) {
    return nameMatches(ADDRESS_SETTING, key);
  }

  private static boolean nameMatches(final Pattern pattern, final String key) {
    return pattern.matcher(key).find()
        || pattern.matcher(withoutIgnoredCharacters(key)).find()
        || pattern.matcher(withoutIgnoredCharacters(key.replace('_', '.'))).find();
  }

  private static String withoutIgnoredCharacters(final String name) {
    final var elements = name.replace('[', '.').replace(']', '.');
    return IGNORED_IN_NAMES.matcher(elements).replaceAll("");
  }

  private static String entry(final ConfigurableEnvironment environment, final String key) {
    if (isSecret(key)) {
      return printableName(secretPrefix(key)) + "=" + MASKED;
    }
    return printableName(key) + "=" + printable(environment, key);
  }

  private static String printableName(final String name) {
    return UNSAFE_IN_NAMES.matcher(name).replaceAll("?");
  }

  private static String secretPrefix(final String key) {
    for (var end = 1; end < key.length(); end++) {
      if (NAME_BOUNDARIES.indexOf(key.charAt(end)) >= 0 && isSecret(key.substring(0, end))) {
        return key.substring(0, end);
      }
    }
    return key;
  }

  private static String printable(final ConfigurableEnvironment environment, final String key) {
    final var value = String.valueOf(environment.getProperty(key));
    final var isAddress =
        isAddressSetting(key)
            || ADDRESS_LIKE.matcher(value).find()
            || !PLAIN.matcher(value).matches();
    return isAddress ? addressWithoutCredentials(value) : value;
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
}
