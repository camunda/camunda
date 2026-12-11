/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class RetryingObjectReaderTest {

  private final List<Duration> sleeps = new ArrayList<>();
  private final RetryingObjectReader reader =
      new RetryingObjectReader(new InMemoryObjectStore(), sleeps::add);

  static Stream<Arguments> failures() {
    return Stream.of(
        Arguments.of(new UncheckedIOException(new IOException("reset")), true),
        Arguments.of(new IllegalStateException("503 Service Unavailable"), true),
        // GCS reports Unavailable without a status code or an IOException cause
        Arguments.of(new RuntimeException("Unavailable"), true),
        Arguments.of(new RuntimeException(new SocketTimeoutException("Read timed out")), true),
        Arguments.of(new RuntimeException(new InterruptedIOException("interrupted")), false),
        Arguments.of(new RuntimeException(new BackupSegmentException.Corrupt("bad CRC")), false),
        Arguments.of(new IllegalArgumentException("Invalid object key"), false));
  }

  @ParameterizedTest
  @MethodSource("failures")
  void shouldRetryOnlyTransientFailures(final RuntimeException failure, final boolean retried) {
    // given
    final var attempts = new AtomicInteger();

    // when
    final var result =
        catchingRetry(
            () -> {
              if (attempts.incrementAndGet() == 1) {
                throw failure;
              }
              return "read";
            });

    // then
    assertThat(attempts).hasValue(retried ? 2 : 1);
    assertThat(result).isEqualTo(retried ? "read" : "failed");
    assertThat(sleeps).hasSize(retried ? 1 : 0);
  }

  @Test
  void shouldGiveUpAfterMaxAttemptsWithGrowingBackoff() {
    // given
    final var attempts = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                reader.retrying(
                    "read key",
                    () -> {
                      attempts.incrementAndGet();
                      throw new IllegalStateException("429 Too Many Requests");
                    }))
        .isInstanceOf(BackupLogException.class)
        .hasMessage("Failed to read key after %d attempt(s)", RetryingObjectReader.MAX_ATTEMPTS);
    assertThat(attempts).hasValue(RetryingObjectReader.MAX_ATTEMPTS);
    assertThat(sleeps).hasSize(RetryingObjectReader.MAX_ATTEMPTS - 1).isSorted();
  }

  @Test
  void shouldNotRetryOnceInterrupted() {
    // given
    final var attempts = new AtomicInteger();
    Thread.currentThread().interrupt();

    // when / then
    try {
      assertThatThrownBy(
              () ->
                  reader.retrying(
                      "read key",
                      () -> {
                        attempts.incrementAndGet();
                        throw new UncheckedIOException(new IOException("reset"));
                      }))
          .isInstanceOf(BackupLogException.class);
    } finally {
      Thread.interrupted();
    }
    assertThat(attempts).hasValue(1);
  }

  private String catchingRetry(final Supplier<String> call) {
    try {
      return reader.retrying("read key", call);
    } catch (final BackupLogException e) {
      return "failed";
    }
  }
}
