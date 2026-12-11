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
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;

final class DeclaredCredentialArgumentsTest {

  private static final String TOKEN = "data.exporters.custom.args.auth.token";
  private static final BiPredicate<String, String> NOTHING_REFERENCED = (tenant, property) -> false;

  @Test
  void shouldWarnAboutALiteralInAnArgumentTheExporterDeclares() {
    // given
    final var camunda = withCustomExporter("custom-token", null);

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      validate("tenant-a", camunda, NOTHING_REFERENCED, false);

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
  void shouldNotWarnAboutAnArgumentThatHeldAReference() {
    // given
    final var camunda = withCustomExporter("resolved-token", null);

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      validate("default", camunda, (tenant, property) -> property.equals(TOKEN), false);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldNotWarnAgainAboutAnArgumentTheOperatorLists() {
    // given
    final var camunda = withCustomExporter("custom-token", List.of("auth.token"));

    // when
    try (final var logs = LogCapturer.capturing(DeclaredCredentialArguments.class, Level.WARN)) {
      validate("default", camunda, NOTHING_REFERENCED, false);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldFailOnALiteralWhenLiteralCredentialsAreRejected() {
    // given
    final var camunda = withCustomExporter("custom-token", null);

    // when / then
    assertThatThrownBy(() -> validate("default", camunda, NOTHING_REFERENCED, true))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda." + TOKEN)
        .hasMessageNotContaining("custom-token");
  }

  private static void validate(
      final String tenantId,
      final Camunda camunda,
      final BiPredicate<String, String> referenced,
      final boolean reject) {
    DeclaredCredentialArguments.validate(
        Map.of(tenantId, camunda),
        Map.of(tenantId, Map.of("custom", Optional.of(Set.of("auth.token")))),
        referenced,
        reject);
  }

  private static Camunda withCustomExporter(final String token, final List<String> listed) {
    final var exporter = new Exporter();
    exporter.setClassName("com.acme.CustomExporter");
    exporter.setArgs(new LinkedHashMap<>(Map.of("auth", Map.of("token", token))));
    exporter.setCredentialArguments(listed);
    final var camunda = new Camunda();
    camunda.getData().getExporters().put("custom", exporter);
    return camunda;
  }
}
