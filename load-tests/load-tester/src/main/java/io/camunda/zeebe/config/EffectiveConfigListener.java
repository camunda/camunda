/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;

/**
 * Logs every configured setting of the load tester and the client as one line at startup.
 *
 * <p>Runs on {@link ApplicationPreparedEvent}, before any bean exists, so the line is printed even
 * when a bean blocks in {@code @PostConstruct} waiting for the cluster. Nothing is mapped by hand:
 * a new setting shows up without a change here.
 */
public final class EffectiveConfigListener
    implements ApplicationListener<ApplicationPreparedEvent> {

  private static final Logger LOG = LoggerFactory.getLogger(EffectiveConfigListener.class);

  /** Compared against names with case, dots and underscores normalized to dashes. */
  private static final List<String> PREFIXES = List.of("load-tester", "camunda-client");

  private static final Pattern SENSITIVE =
      Pattern.compile("secret|password|token|key|credential|auth|mtls|cloud|certificate");

  @Override
  public void onApplicationEvent(final ApplicationPreparedEvent event) {
    final var env = event.getApplicationContext().getEnvironment();
    LOG.info("Effective config: {}", render(env));
  }

  static String render(final ConfigurableEnvironment env) {
    final Map<String, String> settings = new TreeMap<>();
    for (final var source : env.getPropertySources()) {
      if (source instanceof final EnumerablePropertySource<?> enumerable) {
        for (final var name : enumerable.getPropertyNames()) {
          final var normalized = name.toLowerCase().replaceAll("[._]", "-");
          if (PREFIXES.stream().anyMatch(normalized::startsWith)) {
            settings.putIfAbsent(
                name, SENSITIVE.matcher(normalized).find() ? "****" : resolve(env, name));
          }
        }
      }
    }
    return settings.entrySet().stream()
        .map(e -> e.getKey() + "=" + e.getValue())
        .collect(Collectors.joining(", "));
  }

  private static String resolve(final ConfigurableEnvironment env, final String name) {
    try {
      return env.getProperty(name);
    } catch (final RuntimeException e) {
      return "<unresolvable>";
    }
  }
}
