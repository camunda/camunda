/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class CaseTitleTest {

  private static final String FALLBACK = "Loan application";
  // U+1F600, a surrogate pair: two UTF-16 units
  private static final String GRINNING_FACE = "\uD83D\uDE00";

  @Test
  void shouldUseText() {
    // when
    final var title = CaseTitle.of("Loan for ACME", () -> FALLBACK);

    // then
    assertThat(title).isEqualTo("Loan for ACME");
  }

  @Test
  void shouldFallBackForNullText() {
    // when
    final var title = CaseTitle.of(null, () -> FALLBACK);

    // then
    assertThat(title).isEqualTo(FALLBACK);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\t\n"})
  void shouldFallBackForBlankText(final String text) {
    // when
    final var title = CaseTitle.of(text, () -> FALLBACK);

    // then
    assertThat(title).isEqualTo(FALLBACK);
  }

  @Test
  void shouldNotCallFallbackForUsableText() {
    // given
    final var fallbackCalls = new AtomicInteger();

    // when
    CaseTitle.of(
        "Loan for ACME",
        () -> {
          fallbackCalls.incrementAndGet();
          return FALLBACK;
        });

    // then
    assertThat(fallbackCalls).hasValue(0);
  }

  @Test
  void shouldTruncateTitleToMaxLength() {
    // given
    final var text = "a".repeat(CaseTitle.MAX_LENGTH + 10);

    // when
    final var title = CaseTitle.of(text, () -> FALLBACK);

    // then
    assertThat(title).hasSize(CaseTitle.MAX_LENGTH).isEqualTo("a".repeat(253) + "...");
  }

  @Test
  void shouldTruncateFallbackToMaxLength() {
    // when
    final var title = CaseTitle.of(null, () -> "b".repeat(CaseTitle.MAX_LENGTH + 10));

    // then
    assertThat(title).hasSize(CaseTitle.MAX_LENGTH).isEqualTo("b".repeat(253) + "...");
  }

  @Test
  void shouldNotSplitEmojiAtTheCut() {
    // given: the emoji takes units 252 and 253, the cut before the ellipsis falls between them
    final var text = "a".repeat(252) + GRINNING_FACE + "tail";

    // when
    final var title = CaseTitle.of(text, () -> FALLBACK);

    // then
    assertThat(title).isEqualTo("a".repeat(252) + "...");
  }
}
