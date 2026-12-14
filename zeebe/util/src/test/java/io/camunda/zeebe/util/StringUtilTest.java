/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class StringUtilTest {

  @Test
  void shouldReuseEmptyByteArrayForUtf8() {
    // given
    final var emptyBytes = StringUtil.getBytes("");

    // when
    final var defaultBytes = StringUtil.getBytes("");
    final var utf8Bytes = StringUtil.getBytes("", StandardCharsets.UTF_8);

    // then
    assertThat(emptyBytes).isEmpty();
    assertThat(defaultBytes).isSameAs(emptyBytes);
    assertThat(utf8Bytes).isSameAs(emptyBytes);
  }

  @Test
  void shouldReuseEmptyStringForUtf8() {
    // given
    final byte[] emptyBytes = {};

    // when
    final var defaultString = StringUtil.fromBytes(emptyBytes);
    final var utf8String = StringUtil.fromBytes(emptyBytes, StandardCharsets.UTF_8);

    // then
    assertThat(defaultString).isSameAs("");
    assertThat(utf8String).isSameAs("");
  }

  @Test
  void shouldEncodeNonEmptyStringsWithRequestedCharset() {
    // given
    final var value = "café";

    // when
    final var defaultBytes = StringUtil.getBytes(value);
    final var utf16Bytes = StringUtil.getBytes(value, StandardCharsets.UTF_16BE);

    // then
    assertThat(defaultBytes).containsExactly(value.getBytes(StandardCharsets.UTF_8));
    assertThat(utf16Bytes).containsExactly(value.getBytes(StandardCharsets.UTF_16BE));
  }

  @Test
  void shouldDecodeNonEmptyBytesWithRequestedCharset() {
    // given
    final var value = "café";
    final var utf8Bytes = value.getBytes(StandardCharsets.UTF_8);
    final var utf16Bytes = value.getBytes(StandardCharsets.UTF_16BE);

    // when
    final var defaultString = StringUtil.fromBytes(utf8Bytes);
    final var utf16String = StringUtil.fromBytes(utf16Bytes, StandardCharsets.UTF_16BE);

    // then
    assertThat(defaultString).isEqualTo(value);
    assertThat(utf16String).isEqualTo(value);
  }

  @Test
  void shouldRejectNullWhenEncoding() {
    assertThatNullPointerException().isThrownBy(() -> StringUtil.getBytes(null));
    assertThatNullPointerException().isThrownBy(() -> StringUtil.getBytes("", null));
  }

  @Test
  void shouldRejectNullWhenDecoding() {
    assertThatNullPointerException().isThrownBy(() -> StringUtil.fromBytes(null));
    assertThatNullPointerException().isThrownBy(() -> StringUtil.fromBytes(new byte[0], null));
  }
}
