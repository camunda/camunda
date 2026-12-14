/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.usertask;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

final class DisplayNameTruncatorTest {

  private static final String FAMILY = "👨‍👩‍👧‍👦";

  @Test
  void shouldCutLongAsciiText() {
    final var prefix = "Review order A12BH98 – ";
    final var result = DisplayNameTruncator.truncate(prefix + "x".repeat(300));

    assertThat(result)
        .hasSize(256)
        .isEqualTo(prefix + "x".repeat(256 - 3 - prefix.length()) + "...");
  }

  @Test
  void shouldNotSplitEmojiAtTheLimit() {
    final var result = DisplayNameTruncator.truncate("a".repeat(252) + "👍👍" + "more text");

    assertThat(result).hasSize(255).isEqualTo("a".repeat(252) + "...");
  }

  @Test
  void shouldNotSplitGraphemeClusters() {
    final var result = DisplayNameTruncator.truncate(FAMILY.repeat(300));

    assertThat(result).hasSize(256).isEqualTo(FAMILY.repeat(23) + "...");
  }

  @Test
  void shouldKeepTextAtMaxLength() {
    final var text = "a".repeat(256);

    assertThat(DisplayNameTruncator.truncate(text)).isEqualTo(text);
  }

  @Test
  void shouldKeepTextWithTrailingDots() {
    assertThat(DisplayNameTruncator.truncate("Waiting for documents..."))
        .isEqualTo("Waiting for documents...");
  }

  @Test
  void shouldCutOneMegabyteText() {
    final var result = DisplayNameTruncator.truncate("x".repeat(1024 * 1024));

    assertThat(result).hasSize(256).isEqualTo("x".repeat(253) + "...");
  }

  @Test
  void shouldCutTextOneOverTheLimit() {
    assertThat(DisplayNameTruncator.truncate("a".repeat(257))).isEqualTo("a".repeat(253) + "...");
  }

  @Test
  void shouldReturnOnlyEllipsisWhenSingleGraphemeExceedsLimit() {
    assertThat(DisplayNameTruncator.truncate("e" + "́".repeat(300))).isEqualTo("...");
  }

  @Test
  void shouldPassThroughNullAndEmpty() {
    assertThat(DisplayNameTruncator.truncate(null)).isNull();
    assertThat(DisplayNameTruncator.truncate("")).isEmpty();
  }
}
