/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.exporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.data.Exporter;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;

final class DeclaredCredentialArgumentsTest {

  private static final String TOKEN = "data.exporters.custom.args.auth.token";
  private static final Map<String, Optional<Set<String>>> DECLARING_THE_TOKEN =
      Map.of("custom", Optional.of(Set.of("auth.token")));

  @Test
  void shouldWarnAboutALiteralInAnArgumentTheExporterDeclares() {
    // given
    final var own = customExporter("custom-token", null);

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      DeclaredCredentialArguments.validate(
          Map.of(),
          Map.of("tenant-a", Map.of("custom", own)),
          Map.of("tenant-a", running(own)),
          Map.of("tenant-a", DECLARING_THE_TOKEN),
          false);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("camunda.physical-tenants.tenant-a." + TOKEN + " holds")
                      .doesNotContain("custom-token"));
    }
  }

  @Test
  void shouldWarnOnceAboutALiteralThatTenantsInheritFromTheRoot() {
    // given
    final var root = customExporter("custom-token", null);

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      DeclaredCredentialArguments.validate(
          Map.of("custom", root),
          Map.of(),
          Map.of("default", running(root), "tenant-a", running(root), "tenant-b", running(root)),
          Map.of(
              "default", DECLARING_THE_TOKEN,
              "tenant-a", DECLARING_THE_TOKEN,
              "tenant-b", DECLARING_THE_TOKEN),
          false);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(warning -> assertThat(warning).startsWith("camunda." + TOKEN + " holds"));
    }
  }

  @Test
  void shouldWarnAboutTheLiteralATenantSetsOverAReferenceOfTheRoot() {
    // given
    final var root = customExporter("secret:token", null);
    final var own = customExporter("custom-token", null);

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      DeclaredCredentialArguments.validate(
          Map.of("custom", root),
          Map.of("tenant-a", Map.of("custom", own)),
          Map.of("default", running(root), "tenant-a", running(own)),
          Map.of("default", DECLARING_THE_TOKEN, "tenant-a", DECLARING_THE_TOKEN),
          false);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("camunda.physical-tenants.tenant-a." + TOKEN + " holds"));
    }
  }

  @Test
  void shouldNotWarnAboutAnArgumentThatHoldsAReference() {
    // given
    final var root = customExporter("secret:token", null);

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      DeclaredCredentialArguments.validate(
          Map.of("custom", root),
          Map.of(),
          Map.of("default", running(customExporter("resolved-token", null))),
          Map.of("default", DECLARING_THE_TOKEN),
          false);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldNotWarnAgainAboutAnArgumentTheOperatorLists() {
    // given
    final var root = customExporter("custom-token", List.of("auth.token"));

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      DeclaredCredentialArguments.validate(
          Map.of("custom", root),
          Map.of(),
          Map.of("default", running(root)),
          Map.of("default", DECLARING_THE_TOKEN),
          false);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldRecogniseTheDeclaredCredentialAfterTheMergerNormalisesItsKey() {
    // given
    final var root = customExporter("unused", null);
    root.setArgs(Map.of("auth", Map.of("api-key", "custom-token")));
    final var merged = customExporter("unused", null);
    merged.setArgs(Map.of("auth", Map.of("apikey", "custom-token")));

    // when / then
    assertThatThrownBy(
            () ->
                DeclaredCredentialArguments.validate(
                    Map.of("custom", root),
                    Map.of(),
                    Map.of("tenant-a", running(merged)),
                    Map.of("tenant-a", Map.of("custom", Optional.of(Set.of("auth.apiKey")))),
                    true))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda.data.exporters.custom.args.auth.api-key")
        .hasMessageNotContaining("custom-token");
  }

  @Test
  void shouldRejectALiteralInADottedKeyEvenWhenTheNestedValueIsAReference() {
    // given
    final var root = customExporter("secret:token", null);
    root.getArgs().put("auth.token", "custom-token");

    // when / then
    assertThatThrownBy(
            () ->
                DeclaredCredentialArguments.validate(
                    Map.of("custom", root),
                    Map.of(),
                    Map.of("default", running(root)),
                    Map.of("default", DECLARING_THE_TOKEN),
                    true))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda." + TOKEN)
        .hasMessageNotContaining("custom-token");
  }

  @Test
  void shouldFailOnALiteralWhenLiteralCredentialsAreRejected() {
    // given
    final var root = customExporter("custom-token", null);

    // when / then
    assertThatThrownBy(
            () ->
                DeclaredCredentialArguments.validate(
                    Map.of("custom", root),
                    Map.of(),
                    Map.of("default", running(root)),
                    Map.of("default", DECLARING_THE_TOKEN),
                    true))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda." + TOKEN)
        .hasMessageNotContaining("custom-token");
  }

  @Test
  void shouldReturnTheValuesOfTheDeclaredArgumentsToMask() {
    // given
    final var root = customExporter("root-token", null);
    root.getArgs().put("level", "INFO");
    final var resolved = customExporter("tenant-token", List.of("auth.token"));
    final var broker = new ExporterCfg();
    broker.setArgs(Map.of("auth.token", "broker-token", "level", "DEBUG"));

    // when
    final var values =
        DeclaredCredentialArguments.valuesToMask(Set.of("auth.token"), root, resolved, broker);

    // then
    assertThat(values).containsExactlyInAnyOrder("root-token", "tenant-token", "broker-token");
  }

  private static Exporter customExporter(final String token, final List<String> listed) {
    final var exporter = new Exporter();
    exporter.setClassName("com.acme.CustomExporter");
    exporter.setArgs(new LinkedHashMap<>(Map.of("auth", Map.of("token", token))));
    exporter.setCredentialArguments(listed);
    return exporter;
  }

  private static Camunda running(final Exporter exporter) {
    final var camunda = new Camunda();
    camunda.getData().getExporters().put("custom", exporter);
    return camunda;
  }
}
