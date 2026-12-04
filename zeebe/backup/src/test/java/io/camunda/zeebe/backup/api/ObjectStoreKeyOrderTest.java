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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

final class ObjectStoreKeyOrderTest {

  private static final List<String> KEYS =
      List.of(
          "",
          "a",
          "a/",
          "a/b",
          "ab",
          "\u007F",
          "\u0080",
          "\u07FF",
          "\u0800",
          "\uD7FF",
          "\uE000",
          "\uFFFF",
          "\uD800\uDC00",
          "\uD800\uDFFF",
          "\uDBFF\uDFFF",
          "p/\uE000",
          "p/\uD800\uDC00",
          "p/\uD800\uDC00x",
          "p/\uFFFFx");

  @Test
  void shouldCompareKeysByUnsignedUtf8Bytes() {
    for (final var left : KEYS) {
      for (final var right : KEYS) {
        // when
        final int actual = ObjectStore.compareKeysUtf8(left, right);

        // then
        assertThat(Integer.signum(actual))
            .as("compare(%s, %s)", escape(left), escape(right))
            .isEqualTo(Integer.signum(compareUtf8Bytes(left, right)));
      }
    }
  }

  @Test
  void shouldSortBmpPrivateUseBeforeSupplementaryCharacters() {
    // when
    final int result = ObjectStore.compareKeysUtf8("p/\uE000", "p/\uD800\uDC00");

    // then
    assertThat(result).isNegative();
    assertThat("p/\uE000".compareTo("p/\uD800\uDC00")).isPositive();
  }

  @ParameterizedTest
  @ValueSource(strings = {"p/\uD800", "p/\uDC00", "p/\uD800a", "p/\uDC00\uD800"})
  void shouldRejectUnpairedUtf16Surrogates(final String malformed) {
    // when / then
    assertThatThrownBy(() -> ObjectStore.validateKey(malformed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ObjectStore.validatePrefix(malformed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ObjectStore.validateStartAfter(malformed))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldAcceptValidSurrogatePairs() {
    // when / then
    ObjectStore.validateKey("p/\uD800\uDC00");
    ObjectStore.validatePrefix("p/\uD800\uDC00/");
  }

  @Test
  void shouldNotReplaceTargetWhenGetToFileStreamCloseFails(@TempDir final Path tempDir)
      throws Exception {
    // given
    final var target = tempDir.resolve("existing.bin");
    Files.writeString(target, "original");
    final ObjectStore failingCloseStore =
        Mockito.mock(ObjectStore.class, Mockito.CALLS_REAL_METHODS);
    Mockito.doReturn(
            Optional.of(
                new ByteArrayInputStream("replacement".getBytes(StandardCharsets.UTF_8)) {
                  @Override
                  public void close() throws IOException {
                    throw new IOException("close boom");
                  }
                }))
        .when(failingCloseStore)
        .openStream("k");

    // when / then
    assertThatThrownBy(() -> failingCloseStore.getToFile("k", target))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(IOException.class);
    assertThat(Files.readString(target)).isEqualTo("original");
    try (final var entries = Files.list(tempDir)) {
      assertThat(entries.toList()).containsExactly(target);
    }
  }

  private static int compareUtf8Bytes(final String left, final String right) {
    return Arrays.compareUnsigned(
        left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
  }

  private static String escape(final String value) {
    return value.chars().mapToObj("\\u%04X"::formatted).reduce("", String::concat);
  }
}
