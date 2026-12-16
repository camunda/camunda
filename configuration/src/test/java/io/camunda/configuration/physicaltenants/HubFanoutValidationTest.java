/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNoException;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class HubFanoutValidationTest {

  private final HubFanoutValidation validation = new HubFanoutValidation();

  @Test
  void shouldAcceptTheDefaults() {
    // when - then
    assertThatNoException().isThrownBy(() -> validation.validate(Map.of("default", new Camunda())));
  }

  @Test
  void shouldRefuseAPollWaitOfZero() {
    // given
    final var camunda = new Camunda();
    camunda.getHub().getFanout().setPollWait(Duration.ZERO);

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> validation.validate(Map.of("default", camunda)))
        .withMessageContaining("camunda.hub.fanout.poll-wait");
  }

  @Test
  void shouldRefuseANegativeBackoff() {
    // given
    final var camunda = new Camunda();
    camunda.getHub().getFanout().setBackoff(Duration.ofSeconds(-1));

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> validation.validate(Map.of("default", camunda)))
        .withMessageContaining("camunda.hub.fanout.backoff");
  }
}
