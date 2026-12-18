/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

final class MigratorSettingsTest {

  @Test
  void shouldReadTheJobUidFromTheEnvironmentVariable() {
    // given
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("ES9_MIGRATION_JOB_UID", "uid-1")));

    // when / then
    assertThat(new MigratorSettings(environment).jobUid()).isEqualTo("uid-1");
  }

  @Test
  void shouldFailWhenTheJobUidIsBlank() {
    // given
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("ES9_MIGRATION_JOB_UID", "  ")));

    // when / then
    assertThatThrownBy(() -> new MigratorSettings(environment).jobUid())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_JOB_UID");
  }

  @Test
  void shouldFailWhenTheJobUidIsMissing() {
    // given
    final var environment = new StandardEnvironment();
    // a real shell variable of the same name must not leak into the test
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);

    // when / then
    assertThatThrownBy(() -> new MigratorSettings(environment).jobUid())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_JOB_UID");
  }

  @Test
  void shouldDefaultTheSettingsThatAreNotSet() {
    // given
    final var settings = new MigratorSettings(environmentWith(Map.of()));

    // when / then
    assertThat(settings.requiredFreeShards())
        .isEqualTo(MigratorSettings.DEFAULT_REQUIRED_FREE_SHARDS);
    assertThat(settings.waitSlice()).isEqualTo(Duration.ofSeconds(20));
    assertThat(settings.greenTimeout()).isEqualTo(Duration.ofHours(6));
    assertThat(settings.quiescenceTimeout()).isEqualTo(Duration.ofMinutes(5));
    assertThat(settings.ilmTimeout()).isEqualTo(Duration.ofMinutes(1));
    assertThat(settings.systemFeaturesTimeout()).isEqualTo(Duration.ofMinutes(10));
  }

  @Test
  void shouldReadTheSettingsFromTheEnvironmentVariables() {
    // given
    final var settings =
        new MigratorSettings(
            environmentWith(
                Map.of(
                    "ES9_MIGRATION_REQUIRED_FREE_SHARDS", "12",
                    "ES9_MIGRATION_WAIT_SLICE", "5s",
                    "ES9_MIGRATION_GREEN_TIMEOUT", "PT90M",
                    "ES9_MIGRATION_QUIESCENCE_TIMEOUT", "2m",
                    "ES9_MIGRATION_ILM_TIMEOUT", "30s",
                    "ES9_MIGRATION_SYSTEM_FEATURES_TIMEOUT", "3m")));

    // when / then
    assertThat(settings.requiredFreeShards()).isEqualTo(12);
    assertThat(settings.waitSlice()).isEqualTo(Duration.ofSeconds(5));
    assertThat(settings.greenTimeout()).isEqualTo(Duration.ofMinutes(90));
    assertThat(settings.quiescenceTimeout()).isEqualTo(Duration.ofMinutes(2));
    assertThat(settings.ilmTimeout()).isEqualTo(Duration.ofSeconds(30));
    assertThat(settings.systemFeaturesTimeout()).isEqualTo(Duration.ofMinutes(3));
  }

  @Test
  void shouldReadADurationWithoutAUnitAsSeconds() {
    // given
    final var settings =
        new MigratorSettings(environmentWith(Map.of("ES9_MIGRATION_WAIT_SLICE", "30")));

    // when / then
    assertThat(settings.waitSlice()).isEqualTo(Duration.ofSeconds(30));
  }

  @Test
  void shouldFailWhenADurationCannotBeRead() {
    // given
    final var settings =
        new MigratorSettings(environmentWith(Map.of("ES9_MIGRATION_WAIT_SLICE", "soon")));

    // when / then
    assertThatThrownBy(settings::waitSlice)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_WAIT_SLICE")
        .hasMessageContaining("soon");
  }

  @Test
  void shouldFailWhenADurationIsNotPositive() {
    // given
    final var settings =
        new MigratorSettings(environmentWith(Map.of("ES9_MIGRATION_GREEN_TIMEOUT", "0s")));

    // when / then
    assertThatThrownBy(settings::greenTimeout)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_GREEN_TIMEOUT must be positive");
  }

  private static StandardEnvironment environmentWith(final Map<String, Object> variables) {
    final var environment = new StandardEnvironment();
    // real shell variables of the same names must not leak into the test
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    environment.getPropertySources().addFirst(new MapPropertySource("test", variables));
    return environment;
  }
}
