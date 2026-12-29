/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.application.commons.secrets.ConfigurationSanitization;
import io.camunda.zeebe.shared.ConfigSanitizingFunction.ConfigSanitizingProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.endpoint.SanitizableData;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

final class ConfigSanitizingFunctionTest {

  private static final List<String> PRODUCTION_KEYWORDS =
      List.of(
          "user",
          "pass",
          "secret",
          "license",
          "accessKey",
          "accountKey",
          "token",
          "connectionString",
          "ssec");

  private final ConfigurationSanitization sanitization = new ConfigurationSanitization();
  private final ConfigSanitizingFunction function =
      new ConfigSanitizingFunction(
          new ConfigSanitizingProperties(PRODUCTION_KEYWORDS), sanitization);

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(ConfigurationSanitization.class)
          .withUserConfiguration(ConfigSanitizingFunction.class);

  @Test
  void shouldMaskDefaultKeywordsWithoutPackagedProperties() {
    // given / when
    contextRunner.run(
        context -> {
          // then
          assertThat(context).hasNotFailed();
          final var sanitizer = context.getBean(ConfigSanitizingFunction.class);
          for (final var keyword : PRODUCTION_KEYWORDS) {
            final var data = new SanitizableData(null, "config." + keyword, "value");
            assertThat(sanitizer.apply(data).getValue())
                .as(keyword)
                .isEqualTo(SanitizableData.SANITIZED_VALUE);
          }
        });
  }

  @Test
  void shouldUseConfiguredKeywordsInsteadOfDefaults() {
    // given
    final var runner = contextRunner.withPropertyValues("management.sanitize.keywords=custom");

    // when
    runner.run(
        context -> {
          // then
          final var sanitizer = context.getBean(ConfigSanitizingFunction.class);
          assertThat(
                  sanitizer.apply(new SanitizableData(null, "config.custom", "value")).getValue())
              .isEqualTo(SanitizableData.SANITIZED_VALUE);
          assertThat(
                  sanitizer.apply(new SanitizableData(null, "config.license", "value")).getValue())
              .isEqualTo("value");
        });
  }

  @Test
  void shouldMaskCredentialsEvenWhenNoKeywordMatches() {
    // given
    final var value = "declared-credential";
    sanitization.registerLoadedLegacyExporter("custom", List.of(value));
    final var data =
        new SanitizableData(null, "zeebe.broker.exporters.custom.args.auth.bearer", value);

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo(SanitizableData.SANITIZED_VALUE);
  }

  @Test
  void shouldNotSanitizeAnotherValueOfAnUnrelatedKey() {
    // given
    final var data = new SanitizableData(null, "camunda.data.exporters.custom.args.level", "INFO");

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo("INFO");
  }

  @Test
  void shouldSanitizeLicenseKey() {
    // given
    final var data = new SanitizableData(null, "camunda.license.key", "my-secret-license");

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo(SanitizableData.SANITIZED_VALUE);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "camunda.data.primary-storage.backup.s3.ssec-key",
        "camunda.data.primaryStorage.backup.s3.ssecKey",
        "zeebe.broker.data.backup.s3.ssecKey",
        "CAMUNDA_DATA_PRIMARYSTORAGE_BACKUP_S3_SSECKEY"
      })
  void shouldSanitizeS3SsecKey(final String key) {
    // given
    final var data = new SanitizableData(null, key, "my-ssec-key");

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo(SanitizableData.SANITIZED_VALUE);
  }

  @Test
  void shouldNotSanitizeUnrelatedKeyProperty() {
    // given
    final var data = new SanitizableData(null, "camunda.security.key-alias", "my-alias");

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo("my-alias");
  }

  @Test
  void shouldNotSanitizeUnrelatedProperty() {
    // given
    final var data = new SanitizableData(null, "server.port", "8080");

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo("8080");
  }

  @Test
  void shouldSanitizeCaseInsensitively() {
    // given
    final var data = new SanitizableData(null, "CAMUNDA_LICENSE_KEY", "my-secret-license");

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isEqualTo(SanitizableData.SANITIZED_VALUE);
  }

  @Test
  void shouldNotSanitizeWhenValueIsNull() {
    // given
    final var data = new SanitizableData(null, "camunda.license.key", null);

    // when
    final var result = function.apply(data);

    // then
    assertThat(result.getValue()).isNull();
  }
}
