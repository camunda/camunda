/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

final class TextTruncatorTest {

  private static final int MAX_LENGTH = 256;
  private static final String FAMILY = "👨‍👩‍👧‍👦";

  @Test
  void shouldCutLongAsciiText() {
    final var prefix = "Review order A12BH98 – ";
    final var result = TextTruncator.truncate(prefix + "x".repeat(300), MAX_LENGTH);

    assertThat(result)
        .hasSize(256)
        .isEqualTo(prefix + "x".repeat(256 - 3 - prefix.length()) + "...");
  }

  @Test
  void shouldNotSplitEmojiAtTheLimit() {
    final var result = TextTruncator.truncate("a".repeat(252) + "👍👍" + "more text", MAX_LENGTH);

    assertThat(result).hasSize(255).isEqualTo("a".repeat(252) + "...");
  }

  @Test
  void shouldNotSplitGraphemeClusters() {
    final var result = TextTruncator.truncate(FAMILY.repeat(300), MAX_LENGTH);

    assertThat(result).hasSize(256).isEqualTo(FAMILY.repeat(23) + "...");
  }

  @Test
  void shouldKeepTextAtMaxLength() {
    final var text = "a".repeat(256);

    assertThat(TextTruncator.truncate(text, MAX_LENGTH)).isEqualTo(text);
  }

  @Test
  void shouldKeepTextWithTrailingDots() {
    assertThat(TextTruncator.truncate("Waiting for documents...", MAX_LENGTH))
        .isEqualTo("Waiting for documents...");
  }

  @Test
  void shouldCutOneMegabyteText() {
    final var result = TextTruncator.truncate("x".repeat(1024 * 1024), MAX_LENGTH);

    assertThat(result).hasSize(256).isEqualTo("x".repeat(253) + "...");
  }

  @Test
  void shouldCutTextOneOverTheLimit() {
    assertThat(TextTruncator.truncate("a".repeat(257), MAX_LENGTH))
        .isEqualTo("a".repeat(253) + "...");
  }

  @Test
  void shouldReturnOnlyEllipsisWhenSingleGraphemeExceedsLimit() {
    assertThat(TextTruncator.truncate("e" + "́".repeat(300), MAX_LENGTH)).isEqualTo("...");
  }

  @Test
  void shouldPassThroughNullAndEmpty() {
    assertThat(TextTruncator.truncate(null, MAX_LENGTH)).isNull();
    assertThat(TextTruncator.truncate("", MAX_LENGTH)).isEmpty();
  }
}
