/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.beans.LegacyBrokerBasedProperties;
import io.camunda.configuration.data.Exporter;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class ConfigurationSanitizationTest {

  private final ConfigurationSanitization sanitization = new ConfigurationSanitization();

  @ParameterizedTest
  @ValueSource(
      strings = {
        "camunda.data.exporters.custom.args.auth.bearer",
        "camunda.data.exporters.custom.args.nested.list[0]",
        "zeebe.broker.exporters.custom.args.auth.bearer"
      })
  void shouldMaskResolvedValuesWhateverTheirKey(final String key) {
    // given
    sanitization.registerResolvedValues(List.of("resolved-value"));

    // when / then
    assertThat(sanitization.shouldMask(key, "resolved-value")).isTrue();
    assertThat(sanitization.shouldMask(key, "other-value")).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "camunda.data.exporters.custom.args.level, true",
    "camunda.data.exporters[custom].args[auth.pin], true",
    "camunda.physical-tenants.tenanta.data.exporters.custom.args.hosts[0], true",
    "zeebe.broker.exporters.custom.args.level, true",
    "CAMUNDA_DATA_EXPORTERS_CUSTOM_ARGS_AUTH_PIN, true",
    "camunda.data.exporters.custom.class-name, false",
    "camunda.data.exporters.custom-other.args.level, false",
    "camunda.data.exporters.camundaexporter.args.index.prefix, false"
  })
  void shouldMaskOnlyTheArgumentsOfUnloadedCustomExporters(final String key, final boolean masked) {
    // given
    final var root = customExporterConfiguration();
    root.getData().getExporters().put("camundaexporter", new Exporter());
    sanitization.registerConfiguration(root, Map.of("default", root));

    // when
    final var beforeLoading = sanitization.shouldMask(key, "INFO");
    sanitization.registerLoadedExporter("default", "custom", List.of("declared-value"));

    // then
    assertThat(beforeLoading).isEqualTo(masked);
    assertThat(sanitization.shouldMask(key, "INFO")).isFalse();
    assertThat(sanitization.shouldMask(key, "declared-value")).isTrue();
  }

  @Test
  void shouldMaskOnlyStringArgumentsOfUnloadedExporters() {
    // given
    final var root = customExporterConfiguration();
    sanitization.registerConfiguration(root, Map.of("default", root));
    final var key = "camunda.data.exporters.custom.args.level";

    // when / then
    assertThat(sanitization.shouldMask(key, "42")).isTrue();
    assertThat(sanitization.shouldMask(key, 42)).isFalse();
    assertThat(sanitization.shouldMask(key, true)).isFalse();
  }

  @Test
  void shouldKeepMaskingAnUnloadedExporterWhoseIdDiffersOnlyByCase() {
    // given
    final var root = customExporterConfiguration();
    root.getData().getExporters().put("Custom", new Exporter());
    sanitization.registerConfiguration(root, Map.of("default", root));

    // when
    sanitization.registerLoadedExporter("default", "custom", List.of());

    // then
    final var key = "camunda.data.exporters.Custom.args.level";
    assertThat(sanitization.shouldMask(key, "INFO")).isTrue();
    sanitization.registerLoadedExporter("default", "Custom", List.of());
    assertThat(sanitization.shouldMask(key, "INFO")).isFalse();
  }

  @Test
  void shouldKeepMaskingAnotherTenantsExporterWithTheSameId() {
    // given
    sanitization.registerConfiguration(
        new Camunda(),
        Map.of("default", customExporterConfiguration(), "tenanta", customExporterConfiguration()));

    // when
    sanitization.registerLoadedExporter("default", "custom", List.of());

    // then
    assertThat(
            sanitization.shouldMask(
                "camunda.physical-tenants.default.data.exporters.custom.args.level", "INFO"))
        .isFalse();
    assertThat(
            sanitization.shouldMask(
                "camunda.physical-tenants.tenanta.data.exporters.custom.args.level", "INFO"))
        .isTrue();
  }

  @Test
  void shouldKeepLegacyAndUnifiedBindingsSeparate() {
    // given
    final var legacy = new LegacyBrokerBasedProperties();
    final var exporter = new ExporterCfg();
    exporter.setClassName("com.acme.Exporter");
    legacy.getExporters().put("custom", exporter);
    sanitization.registerLegacyExporters(legacy);
    sanitization.registerConfiguration(customExporterConfiguration(), Map.of());

    // when
    sanitization.registerLoadedExporter("default", "custom", List.of());

    // then
    assertThat(sanitization.shouldMask("camunda.data.exporters.custom.args.level", "INFO"))
        .isFalse();
    assertThat(sanitization.shouldMask("zeebe.broker.exporters.custom.args.level", "INFO"))
        .isTrue();
  }

  private static Camunda customExporterConfiguration() {
    final var configuration = new Camunda();
    final var exporter = new Exporter();
    exporter.setClassName("com.acme.Exporter");
    exporter.setArgs(Map.of("level", "INFO"));
    configuration.getData().getExporters().put("custom", exporter);
    return configuration;
  }
}
