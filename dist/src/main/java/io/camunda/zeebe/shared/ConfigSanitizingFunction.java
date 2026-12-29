/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.shared;

import io.camunda.application.commons.secrets.ConfigurationSanitization;
import io.camunda.zeebe.shared.ConfigSanitizingFunction.ConfigSanitizingProperties;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.actuate.endpoint.SanitizableData;
import org.springframework.boot.actuate.endpoint.SanitizingFunction;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(ConfigSanitizingProperties.class)
public final class ConfigSanitizingFunction implements SanitizingFunction {

  private final List<String> keywords;
  private final ConfigurationSanitization sanitization;

  public ConfigSanitizingFunction(
      final ConfigSanitizingProperties properties, final ConfigurationSanitization sanitization) {
    keywords =
        properties.keywords().stream().map(keyword -> keyword.toLowerCase(Locale.ROOT)).toList();
    this.sanitization = sanitization;
  }

  @Override
  public SanitizableData apply(final SanitizableData data) {
    final var key = data.getKey();
    if (data.getValue() == null || key == null) {
      return data;
    }

    if (sanitization.shouldMask(key, data.getValue()) || matchesKeyword(key)) {
      return data.withSanitizedValue();
    }
    return data;
  }

  private boolean matchesKeyword(final String key) {
    final var normalized = key.toLowerCase(Locale.ROOT);
    return keywords.stream().anyMatch(normalized::contains);
  }

  @ConfigurationProperties(prefix = "management.sanitize")
  public record ConfigSanitizingProperties(
      @DefaultValue({
            "user",
            "pass",
            "secret",
            "license",
            "accessKey",
            "accountKey",
            "token",
            "connectionString",
            "ssec"
          })
          List<String> keywords) {}
}
