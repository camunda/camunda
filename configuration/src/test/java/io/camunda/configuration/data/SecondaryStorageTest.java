/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class SecondaryStorageTest {

  private static final String LEGACY_TYPE = "camunda.database.type";

  private final MockEnvironment environment = new MockEnvironment();

  @AfterEach
  void clearPinnedEnvironment() {
    UnifiedConfigurationHelper.setCustomEnvironment(null);
  }

  @Test
  void shouldNotRevalidateLegacyPropertiesOnRepeatedReads() {
    // given a type that resolves once against a matching legacy property
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
    environment.setProperty(LEGACY_TYPE, "opensearch");
    final var secondaryStorage = new SecondaryStorage();
    secondaryStorage.setType(SecondaryStorageType.opensearch);
    assertThat(secondaryStorage.getType()).isEqualTo(SecondaryStorageType.opensearch);

    // when the legacy property now conflicts, a re-validation would fail
    environment.setProperty(LEGACY_TYPE, "elasticsearch");

    // then the repeated read serves the already resolved type
    assertThat(secondaryStorage.getType()).isEqualTo(SecondaryStorageType.opensearch);
  }

  @Test
  void shouldRevalidateAfterTypeIsSet() {
    // given a resolved type
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
    environment.setProperty(LEGACY_TYPE, "opensearch");
    final var secondaryStorage = new SecondaryStorage();
    secondaryStorage.setType(SecondaryStorageType.opensearch);
    secondaryStorage.getType();

    // when the type is set again while the legacy property conflicts with it
    environment.setProperty(LEGACY_TYPE, "elasticsearch");
    secondaryStorage.setType(SecondaryStorageType.opensearch);

    // then the new value is validated instead of the cached one being served
    assertThatThrownBy(secondaryStorage::getType).isInstanceOf(UnifiedConfigurationException.class);
  }
}
