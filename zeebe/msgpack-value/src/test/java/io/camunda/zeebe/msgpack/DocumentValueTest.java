/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.msgpack.spec.MsgPackCodes;
import io.camunda.zeebe.msgpack.value.DocumentValue;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class DocumentValueTest {

  @Test
  void shouldNormalizeEmptyAndNilToTheSharedEmptyMap() {
    // given
    final var empty = new UnsafeBuffer(new byte[0]);
    final var nil = new UnsafeBuffer(new byte[] {MsgPackCodes.NIL});

    // when
    final var fromEmpty = DocumentValue.normalize(empty);
    final var fromNil = DocumentValue.normalize(nil);

    // then
    assertThat(fromEmpty).isSameAs(DocumentValue.EMPTY_DOCUMENT);
    assertThat(fromNil).isSameAs(DocumentValue.EMPTY_DOCUMENT);
    assertThat(fromNil).isEqualTo(new UnsafeBuffer(new byte[] {(byte) 0x80}));
  }

  @Test
  void shouldKeepTheOriginalMapView() {
    // given a map between two non-map bytes
    final var bytes = new byte[] {0, (byte) 0x81, (byte) 0xa1, 'a', 1, 0};
    final var map = new UnsafeBuffer(bytes, 1, 4);
    final var value = new DocumentValue();

    // when
    final var normalized = DocumentValue.normalize(map);
    value.wrap(new UnsafeBuffer(bytes), 1, 4);

    // then
    assertThat(normalized).isSameAs(map);
    assertThat(value.getValue()).isEqualTo(map);
  }

  @Test
  void shouldOnlyTreatNilAsEmptyWhenItOccupiesTheWholeSlice() {
    // given
    final var buffer = new UnsafeBuffer(new byte[] {(byte) 0x80, MsgPackCodes.NIL, 1});
    final var value = new DocumentValue();

    // when
    value.wrap(buffer, 1, 1);

    // then
    assertThat(value.getValue()).isEqualTo(DocumentValue.EMPTY_DOCUMENT);
    assertThatThrownBy(() -> value.wrap(buffer, 1, 2))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Expected document to be a root level object, but was 'NIL'");
  }

  @Test
  void shouldRejectANonMapRoot() {
    // given
    final var array = new UnsafeBuffer(new byte[] {(byte) 0x90});

    // when - then
    assertThatThrownBy(() -> DocumentValue.normalize(array))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Expected document to be a root level object, but was 'ARRAY'");
  }
}
