/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

final class EnsureUtilTest {

  @Test
  void shouldReturnDurationEqualToMinimum() {
    // when
    final var result =
        EnsureUtil.ensureAtLeast("interval", Duration.ofSeconds(1), Duration.ofSeconds(1));

    // then
    assertThat(result).isEqualTo(Duration.ofSeconds(1));
  }

  @Test
  void shouldRejectDurationShorterThanMinimum() {
    // when + then
    assertThatThrownBy(
            () ->
                EnsureUtil.ensureAtLeast("interval", Duration.ofMillis(999), Duration.ofSeconds(1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("interval must be at least PT1S, but was PT0.999S");
  }

  @Test
  void shouldRejectMissingDuration() {
    // when + then
    assertThatThrownBy(() -> EnsureUtil.ensureAtLeast("interval", null, Duration.ofSeconds(1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("interval must be at least PT1S, but was null");
  }
}
