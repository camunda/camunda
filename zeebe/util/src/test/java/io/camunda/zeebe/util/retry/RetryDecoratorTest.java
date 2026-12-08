/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.retry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.agrona.LangUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

final class RetryDecoratorTest {

  private final List<Duration> recordedDelays = new ArrayList<>();
  private RetryConfiguration retryConfiguration;
  private RetryDecorator retryDecorator;

  @BeforeEach
  void setUp() {
    retryConfiguration = new RetryConfiguration();
    retryConfiguration.setMaxRetries(2);
    retryDecorator = new RetryDecorator(retryConfiguration, e -> true, recordedDelays::add);
  }

  @Test
  void shouldDecorateCheckedRunnableRetryOnSneakyThrows() {
    // given
    final Runnable runnable = mock(Runnable.class);
    doAnswer(
            a -> {
              LangUtil.rethrowUnchecked(new Exception("Sneaky throws"));
              return null;
            })
        .doAnswer(a -> null)
        .when(runnable)
        .run();

    // when
    retryDecorator.decorateCheckedRunnable("operation", runnable::run);

    // then
    verify(runnable, times(2)).run();
    assertThat(recordedDelays).hasSize(1);
  }

  @Test
  void shouldDecorateRunnableNotRetryOnSneakyThrows() {
    // given
    final Runnable runnable = mock(Runnable.class);
    doAnswer(
            a -> {
              LangUtil.rethrowUnchecked(new Exception("Sneaky throws"));
              return null;
            })
        .doAnswer(a -> null)
        .when(runnable)
        .run();

    // when / then
    assertThatThrownBy(() -> retryDecorator.decorate("operation", runnable))
        .isInstanceOf(Exception.class)
        .hasMessage("Sneaky throws");
    verify(runnable, times(1)).run();
    assertThat(recordedDelays).isEmpty();
  }

  @Test
  void shouldRetryRunnableOnRuntimeExceptionUntilSuccess() {
    // given
    final var attempts = new AtomicInteger();

    // when
    retryDecorator.decorate(
        "operation",
        () -> {
          if (attempts.incrementAndGet() == 1) {
            throw new IllegalStateException("transient");
          }
        });

    // then
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(recordedDelays).hasSize(1);
  }

  @Test
  void shouldNotRetryWhenExceptionPredicateDoesNotMatch() {
    // given
    final var decorator = retryDecorator.withRetryOnExceptions(IOException.class);
    final var attempts = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                decorator.decorate(
                    "operation",
                    () -> {
                      attempts.incrementAndGet();
                      throw new IllegalArgumentException("non-retryable");
                    }))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("non-retryable");
    assertThat(attempts.get()).isEqualTo(1);
    assertThat(recordedDelays).isEmpty();
  }

  @Test
  void shouldRetryMatchingExceptionSubclass() throws Exception {
    // given
    final var decorator = retryDecorator.withRetryOnExceptions(Exception.class);
    final var attempts = new AtomicInteger();

    // when
    final var result =
        decorator.decorate(
            "operation",
            () -> {
              if (attempts.incrementAndGet() == 1) {
                throw new IOException("transient");
              }
              return "ok";
            },
            ignored -> false);

    // then
    assertThat(result).isEqualTo("ok");
    assertThat(attempts.get()).isEqualTo(2);
  }

  @Test
  void shouldRetryCallableWhenResultPredicateMatches() throws Exception {
    // given
    retryConfiguration.setMaxRetries(3);
    final var attempts = new AtomicInteger();

    // when
    final var result =
        retryDecorator.decorate("operation", attempts::incrementAndGet, value -> value < 3);

    // then
    assertThat(result).isEqualTo(3);
    assertThat(recordedDelays).hasSize(2);
  }

  @Test
  void shouldReturnLastResultWhenRetriesExhaustedOnResultPredicate() throws Exception {
    // given
    retryConfiguration.setMaxRetries(2);
    final var attempts = new AtomicInteger();

    // when
    final var result =
        retryDecorator.decorate("operation", attempts::incrementAndGet, value -> true);

    // then
    assertThat(result).isEqualTo(2);
    assertThat(recordedDelays).hasSize(1);
  }

  @Test
  void shouldBackoffExponentiallyUpToMaxDelay() {
    // given
    retryConfiguration.setMaxRetries(30);
    retryConfiguration.setMinRetryDelay(Duration.ofMillis(100));
    retryConfiguration.setMaxRetryDelay(Duration.ofMillis(200));
    retryConfiguration.setRetryDelayMultiplier(2.0);

    // when / then
    assertThatThrownBy(
            () ->
                retryDecorator.decorate(
                    "operation",
                    () -> {
                      throw new IllegalStateException("fail");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(recordedDelays).hasSize(29);
    assertThat(recordedDelays.get(0)).isBetween(Duration.ofMillis(90), Duration.ofMillis(110));
    assertThat(recordedDelays.get(1)).isBetween(Duration.ofMillis(162), Duration.ofMillis(200));
    assertThat(recordedDelays.subList(2, recordedDelays.size()))
        .allSatisfy(
            delay -> assertThat(delay).isBetween(Duration.ofMillis(180), Duration.ofMillis(200)));
  }

  @Test
  void shouldUseConstantDelayWhenMultiplierIsOne() {
    // given
    retryConfiguration.setMaxRetries(3);
    retryConfiguration.setMinRetryDelay(Duration.ofMillis(50));
    retryConfiguration.setMaxRetryDelay(Duration.ofMillis(200));
    retryConfiguration.setRetryDelayMultiplier(1.0);

    // when / then
    assertThatThrownBy(
            () ->
                retryDecorator.decorate(
                    "operation",
                    () -> {
                      throw new IllegalStateException("fail");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(recordedDelays).containsExactly(Duration.ofMillis(50), Duration.ofMillis(50));
  }

  @Test
  void shouldStopRetryingAndRestoreInterruptFlagWhenInterrupted() {
    // given
    retryConfiguration.setMaxRetries(5);
    final var interruptingDecorator =
        new RetryDecorator(
            retryConfiguration,
            e -> true,
            delay -> {
              throw new InterruptedException("stop");
            });
    final var attempts = new AtomicInteger();

    // when / then
    try {
      assertThatThrownBy(
              () ->
                  interruptingDecorator.decorate(
                      "operation",
                      () -> {
                        attempts.incrementAndGet();
                        throw new IllegalStateException("fail");
                      }))
          .isInstanceOf(IllegalStateException.class);
      assertThat(attempts.get()).isEqualTo(1);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void shouldCancelAndRestoreInterruptFlagWhenInterruptedOnResultRetry() {
    // given
    retryConfiguration.setMaxRetries(5);
    final var sleepCalls = new AtomicInteger();
    final var interruptingDecorator =
        new RetryDecorator(
            retryConfiguration,
            e -> true,
            delay -> {
              sleepCalls.incrementAndGet();
              throw new InterruptedException("stop");
            });
    final var attempts = new AtomicInteger();

    // when / then
    try {
      assertThatThrownBy(
              () ->
                  interruptingDecorator.decorate(
                      "operation", attempts::incrementAndGet, value -> true))
          .isInstanceOf(CancellationException.class)
          .hasCauseInstanceOf(InterruptedException.class);
      assertThat(attempts.get()).isEqualTo(1);
      assertThat(sleepCalls.get()).isEqualTo(1);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void shouldRejectNonPositiveMaxRetries(final int invalidMaxRetries) {
    // given
    retryConfiguration.setMaxRetries(invalidMaxRetries);

    // when / then
    assertThatThrownBy(() -> retryDecorator.decorate("operation", () -> {}))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @MethodSource("delaysBelowOneMillisecond")
  void shouldRejectMinDelayBelowOneMillisecond(final Duration invalidMinDelay) {
    // given
    retryConfiguration.setMinRetryDelay(invalidMinDelay);

    // when / then
    assertThatThrownBy(() -> retryDecorator.decorate("operation", () -> {}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("minRetryDelay must be at least");
  }

  @ParameterizedTest
  @MethodSource("delaysBelowOneMillisecond")
  void shouldRejectMaxDelayBelowOneMillisecond(final Duration invalidMaxDelay) {
    // given
    retryConfiguration.setMaxRetryDelay(invalidMaxDelay);

    // when / then
    assertThatThrownBy(() -> retryDecorator.decorate("operation", () -> {}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxRetryDelay must be at least");
  }

  @Test
  void shouldAllowOneMillisecondMinAndMaxDelay() {
    // given
    retryConfiguration.setMaxRetries(3);
    retryConfiguration.setMinRetryDelay(Duration.ofMillis(1));
    retryConfiguration.setMaxRetryDelay(Duration.ofMillis(1));
    retryConfiguration.setRetryDelayMultiplier(2.0);

    // when / then
    assertThatThrownBy(
            () ->
                retryDecorator.decorate(
                    "operation",
                    () -> {
                      throw new IllegalStateException("fail");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(recordedDelays).containsExactly(Duration.ofMillis(1), Duration.ofMillis(1));
  }

  private static Stream<Duration> delaysBelowOneMillisecond() {
    return Stream.of(
        Duration.ofMillis(-1),
        Duration.ZERO,
        Duration.ofNanos(1),
        Duration.ofNanos(500_000),
        Duration.ofNanos(999_999));
  }

  @Test
  void shouldRejectMinDelayGreaterThanMaxDelay() {
    // given
    retryConfiguration.setMinRetryDelay(Duration.ofSeconds(2));
    retryConfiguration.setMaxRetryDelay(Duration.ofSeconds(1));

    // when / then
    assertThatThrownBy(() -> retryDecorator.decorate("operation", () -> {}))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(doubles = {0.5, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY})
  void shouldRejectMultiplierBelowOne(final double invalidMultiplier) {
    // given
    retryConfiguration.setRetryDelayMultiplier(invalidMultiplier);

    // when / then
    assertThatThrownBy(() -> retryDecorator.decorate("operation", () -> {}))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldUseExpectedDefaultRetryConfiguration() {
    // given
    final var defaults = new RetryConfiguration();

    // then
    assertThat(defaults.getMaxRetries()).isEqualTo(3);
    assertThat(defaults.getMinRetryDelay()).isEqualTo(Duration.ofMillis(500));
    assertThat(defaults.getMaxRetryDelay()).isEqualTo(Duration.ofMillis(30_000));
    assertThat(defaults.getRetryDelayMultiplier()).isEqualTo(1.5);
  }
}
