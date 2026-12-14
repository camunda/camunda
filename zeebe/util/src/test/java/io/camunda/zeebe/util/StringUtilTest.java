/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util;

import static java.nio.charset.StandardCharsets.UTF_16BE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.Test;

final class StringUtilTest {

  @Test
  void shouldReuseEmptyValuesAcrossCharsets() {
    // given
    final var empty = StringUtil.getBytes("");

    // when / then
    assertThat(empty).isEmpty();
    assertThat(StringUtil.getBytes("", UTF_16BE)).isSameAs(empty);
    assertThat(StringUtil.fromBytes(empty)).isSameAs("");
    assertThat(StringUtil.fromBytes(empty, UTF_16BE)).isSameAs("");
  }

  @Test
  void shouldUseTheRequestedCharsetForNonEmptyValues() {
    // given
    final var text = "café";
    final var bytes = text.getBytes(UTF_16BE);

    // when / then
    assertThat(StringUtil.getBytes(text, UTF_16BE)).containsExactly(bytes);
    assertThat(StringUtil.fromBytes(bytes, UTF_16BE)).isEqualTo(text);
  }

  @Test
  void shouldRejectNullCharsetEvenForEmptyValues() {
    // when / then
    assertThatNullPointerException().isThrownBy(() -> StringUtil.getBytes("", null));
    assertThatNullPointerException().isThrownBy(() -> StringUtil.fromBytes(new byte[0], null));
  }
}
