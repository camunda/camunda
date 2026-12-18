/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class CpuAllocationConfigurationTest {
  private static final Duration SAMPLE_PERIOD = Duration.ofMillis(100);

  @ParameterizedTest
  @ValueSource(
      doubles = {-0.01, 1, 1.01, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY})
  void shouldRejectInvalidReservedFraction(final double reservedFraction) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new CpuAllocationConfiguration.Enabled(SAMPLE_PERIOD, reservedFraction))
        .withMessage("CPU reserved fraction must be in [0, 1), but was " + reservedFraction);
  }

  @Test
  void shouldAcceptReservedFractionsAtBothEndsOfTheValidRange() {
    assertThat(new CpuAllocationConfiguration.Enabled(SAMPLE_PERIOD, 0).reservedFraction())
        .isZero();
    final double maximum = Math.nextDown(1.0);
    assertThat(new CpuAllocationConfiguration.Enabled(SAMPLE_PERIOD, maximum).reservedFraction())
        .isEqualTo(maximum);
  }
}
