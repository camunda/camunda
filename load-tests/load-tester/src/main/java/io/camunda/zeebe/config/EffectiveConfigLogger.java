/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.context.properties.ConfigurationPropertiesReportEndpoint;
import org.springframework.boot.actuate.endpoint.SanitizingFunction;
import org.springframework.boot.actuate.endpoint.Show;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Logs the load tester and client settings once the application context is ready, by reusing the
 * report of the actuator's {@code configprops} endpoint. The endpoint masks every value unless it
 * is asked to show them, and it hides a value only if a {@link SanitizingFunction} says so.
 */
@Component
@NullMarked
public final class EffectiveConfigLogger {

  private static final Logger LOGGER = LoggerFactory.getLogger(EffectiveConfigLogger.class);
  private static final List<String> PREFIXES = List.of("load-tester", "camunda.client");
  private static final Pattern URL_WITH_USER_INFO_OR_QUERY =
      Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#]*@.*|.*[?#].*)$");
  private static final List<SanitizingFunction> SANITIZERS =
      List.of(
          SanitizingFunction.sanitizeValue().ifLikelyCredential(),
          SanitizingFunction.sanitizeValue().ifValueStringMatches(URL_WITH_USER_INFO_OR_QUERY));
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @EventListener
  void onApplicationStarted(final ApplicationStartedEvent event) {
    try {
      LOGGER.info("Effective config: {}", describe(event.getApplicationContext()));
    } catch (final Exception e) {
      LOGGER.warn("Could not describe the effective configuration: {}", e.getClass().getName());
    }
  }

  String describe(final ApplicationContext context) {
    final var endpoint = new ConfigurationPropertiesReportEndpoint(SANITIZERS, Show.ALWAYS);
    endpoint.setApplicationContext(context);
    final var settings = new TreeMap<String, Object>();
    for (final var prefix : PREFIXES) {
      endpoint
          .configurationPropertiesWithPrefix(prefix)
          .getContexts()
          .values()
          .forEach(
              described ->
                  described
                      .getBeans()
                      .values()
                      .forEach(bean -> settings.put(bean.getPrefix(), bean.getProperties())));
    }
    try {
      return MAPPER.writeValueAsString(settings);
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }
}
