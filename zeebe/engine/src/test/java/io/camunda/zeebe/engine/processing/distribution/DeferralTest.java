/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

final class DeferralTest {

  @Test
  void shouldRejectANegativeReferenceKey() {
    // when / then
    assertThatThrownBy(() -> Deferral.of(-5)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldBeNoneWhenNotDeferring() {
    // when
    final var deferral = Deferral.none();

    // then
    assertThat(deferral.isNone()).isTrue();
  }

  @Test
  void shouldNotBeNoneForZeroReferenceKey() {
    // when
    final var deferral = Deferral.of(0);

    // then
    assertThat(deferral.isNone()).isFalse();
    assertThat(deferral.referenceKey()).isZero();
  }

  @Test
  void shouldKeepTheReferenceKey() {
    // when
    final var deferral = Deferral.of(42L);

    // then
    assertThat(deferral.isNone()).isFalse();
    assertThat(deferral.referenceKey()).isEqualTo(42L);
  }
}
