/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class KeyEncodingTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "cluster-1",
        "a/b",
        "with space",
        "..",
        ".",
        "100%ok",
        "ü",
        "<default>",
        "t%20x",
        "日本語"
      })
  void shouldRoundTripEncodedPathSegment(final String raw) {
    // given / when
    final var encoded = KeyEncoding.encode(raw);
    final var decoded = KeyEncoding.decodeCanonical(encoded);

    // then
    assertThat(encoded).doesNotContain("/");
    assertThat(decoded).isEqualTo(raw);
  }

  @Test
  void shouldRejectEmptyValueWhenEncoding() {
    // given / when / then
    assertThatThrownBy(() -> KeyEncoding.encode("")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectUnpairedSurrogateWhenEncoding() {
    // given
    final var unpairedSurrogate = "bad-\uD800-id";

    // when / then
    assertThatThrownBy(() -> KeyEncoding.encode(unpairedSurrogate))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        ".",
        "..",
        "abc%2", // truncated escape
        "abc%GG", // invalid hex digits
        "abc%FF", // malformed UTF-8 sequence
        "a%2fb", // lowercase hex escape
        "a%41b", // unnecessary escape of unreserved 'A'
        "a%2Eb", // unnecessary escape of '.' inside segment
        "Ł", // raw non-ASCII character
        "a/b" // raw path separator
      })
  void shouldRejectNonCanonicalOrMalformedEncodedSegment(final String encoded) {
    // given / when / then
    assertThatThrownBy(() -> KeyEncoding.decodeCanonical(encoded))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
