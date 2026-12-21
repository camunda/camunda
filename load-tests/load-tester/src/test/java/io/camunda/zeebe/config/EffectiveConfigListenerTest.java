/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

final class EffectiveConfigListenerTest {

  @Test
  void shouldPrintSettingsFromPropertiesAndEnvironmentVariablesWithPlaceholdersResolved() {
    // given
    final var env = new StandardEnvironment();
    env.getPropertySources()
        .addFirst(
            new MapPropertySource(
                "props",
                Map.of(
                    "load-tester.starter.rate", "${base.rate}",
                    "base.rate", "300",
                    "unrelated.setting", "x")));
    env.getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "env", Map.of("CAMUNDA_CLIENT_REQUEST_TIMEOUT", "30s")));

    // when
    final var line = EffectiveConfigListener.render(env);

    // then
    assertThat(line)
        .contains("load-tester.starter.rate=300", "CAMUNDA_CLIENT_REQUEST_TIMEOUT=30s")
        .doesNotContain("unrelated");
  }

  @Test
  void shouldMaskCredentialsInEverySpelling() {
    // given
    final var env = new StandardEnvironment();
    env.getPropertySources()
        .addFirst(
            new MapPropertySource(
                "props", Map.of("camunda.client.auth.client-secret", "canary-1")));
    env.getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "env",
                Map.of(
                    "CAMUNDA_CLIENT_AUTH_CLIENT_SECRET", "canary-2",
                    "LOAD_TESTER_OPTIMIZE_CLIENT_SECRET", "canary-3")));

    // when
    final var line = EffectiveConfigListener.render(env);

    // then
    assertThat(line).doesNotContain("canary").contains("CAMUNDA_CLIENT_AUTH_CLIENT_SECRET=****");
  }
}
