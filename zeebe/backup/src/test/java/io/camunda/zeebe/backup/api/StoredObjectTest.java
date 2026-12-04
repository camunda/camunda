/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class StoredObjectTest {

  @ParameterizedTest
  @ValueSource(strings = {"", "/a", "a/", "a//b", "a/../b", "a/..", "a\\b", "a\0b"})
  void shouldRejectInvalidKey(final String key) {
    // when / then
    assertThatThrownBy(() -> new StoredObject(key, 0, Instant.EPOCH))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(longs = {-1, Long.MIN_VALUE})
  void shouldRejectNegativeSize(final long size) {
    // when / then
    assertThatThrownBy(() -> new StoredObject("a/b", size, Instant.EPOCH))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, Long.MAX_VALUE})
  void shouldAcceptValidMetadata(final long size) {
    // when
    final var object = new StoredObject("a/b", size, Instant.EPOCH);

    // then
    assertThat(object.size()).isEqualTo(size);
  }
}
