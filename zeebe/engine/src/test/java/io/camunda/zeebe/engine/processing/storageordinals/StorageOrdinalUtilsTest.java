/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class StorageOrdinalUtilsTest {

  @ParameterizedTest
  @ValueSource(ints = {1, 2, 500, 999, 1000})
  void shouldTreatOrdinalInsideReservedRangeAsReserved(final int storageOrdinal) {
    // when
    final var reserved = StorageOrdinalUtils.isReservedOrdinal(storageOrdinal);

    // then
    assertThat(reserved).isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 1001, 2000, Integer.MAX_VALUE})
  void shouldNotTreatOrdinalOutsideReservedRangeAsReserved(final int storageOrdinal) {
    // when
    final var reserved = StorageOrdinalUtils.isReservedOrdinal(storageOrdinal);

    // then
    assertThat(reserved).isFalse();
  }
}
