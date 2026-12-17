/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class VersionInfoTest {

  @ParameterizedTest(name = "{0} < {1}")
  @CsvSource({
    "8.9.0, 8.10.0",
    "8.10.0, 8.10.1",
    "8.10.5, 8.11.0",
    "8.99.99, 9.0.0",
    "0.0.0, 8.10.0"
  })
  void shouldOrderByMajorThenMinorThenPatch(final String lower, final String higher) {
    // given
    final var lowerVersion = VersionInfo.parse(lower);
    final var higherVersion = VersionInfo.parse(higher);

    // then
    assertThat(lowerVersion).isLessThan(higherVersion);
    assertThat(higherVersion).isGreaterThan(lowerVersion);
  }

  @ParameterizedTest
  @CsvSource({"8.10.0, 8.10.0", "8.10.0-SNAPSHOT, 8.10.0", "8.10.0-alpha1, 8.10.0-rc1"})
  void shouldIgnoreQualifiers(final String version, final String other) {
    // then
    assertThat(VersionInfo.parse(version)).isEqualByComparingTo(VersionInfo.parse(other));
  }
}
