/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

import static io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils.describeStorageOrdinal;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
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

  @ParameterizedTest
  @ValueSource(ints = {1001, 1002, 2000, Integer.MAX_VALUE})
  void shouldTreatOrdinalAboveReservedRangeAsDynamic(final int storageOrdinal) {
    // when
    final var dynamic = StorageOrdinalUtils.isDynamicOrdinal(storageOrdinal);

    // then
    assertThat(dynamic).isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 1, 500, 1000})
  void shouldNotTreatOrdinalUpToEndOfReservedRangeAsDynamic(final int storageOrdinal) {
    // when
    final var dynamic = StorageOrdinalUtils.isDynamicOrdinal(storageOrdinal);

    // then
    assertThat(dynamic).isFalse();
  }

  @ParameterizedTest
  @ValueSource(ints = {-2, 0, 1, 11, 1001})
  void shouldDescribeStorageOrdinalAsItsNumber(final int storageOrdinal) {
    // when
    final var text = describeStorageOrdinal(storageOrdinal);

    // then
    assertThat(text).isEqualTo(String.valueOf(storageOrdinal));
  }

  @Test
  void shouldDescribeNoStorageOrdinalAsNone() {
    // when
    final var text = describeStorageOrdinal(StorageOrdinalUtils.NO_STORAGE_ORDINAL);

    // then
    assertThat(text).isEqualTo("none");
    assertThat(StorageOrdinalUtils.NO_STORAGE_ORDINAL).isEqualTo(-1);
  }
}
