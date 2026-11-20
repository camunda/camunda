/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

final class StateStoreTest {

  @Test
  void shouldReadTheJobUidFromTheEnvironmentVariable() {
    // given
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("ES9_MIGRATION_JOB_UID", "uid-1")));

    // when / then
    assertThat(StateStore.jobUid(environment)).isEqualTo("uid-1");
  }

  @Test
  void shouldFailWhenTheJobUidIsBlank() {
    // given
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("ES9_MIGRATION_JOB_UID", "  ")));

    // when / then
    assertThatThrownBy(() -> StateStore.jobUid(environment))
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
    assertThatThrownBy(() -> StateStore.jobUid(environment))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_JOB_UID");
  }
}
