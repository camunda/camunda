/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.api.rest;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.GatewayRestPropertiesOverride;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.gateway.rest.config.GatewayRestConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;

class ApiRestMaxVariableNameBytesTest {

  @ParameterizedTest
  @EnumSource(
      value = SecondaryStorageType.class,
      names = {"elasticsearch", "opensearch"})
  void shouldLimitVariableNameBytesToFitSearchEngineDocumentIds(final SecondaryStorageType type) {
    // when
    final var config = convert(type);

    // then
    assertThat(config.getMaxVariableNameBytes()).isEqualTo(486);
  }

  @ParameterizedTest
  @EnumSource(
      value = SecondaryStorageType.class,
      mode = Mode.EXCLUDE,
      names = {"elasticsearch", "opensearch"})
  void shouldNotLimitVariableNameBytesForOtherStorage(final SecondaryStorageType type) {
    // when
    final var config = convert(type);

    // then
    assertThat(config.getMaxVariableNameBytes()).isEqualTo(Integer.MAX_VALUE);
  }

  private static GatewayRestConfiguration convert(final SecondaryStorageType type) {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(type);
    return new GatewayRestPropertiesOverride.Converter(camunda).convert();
  }
}
