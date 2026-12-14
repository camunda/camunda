/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.HashSet;
import java.util.Random;
import org.junit.jupiter.api.Test;

final class OutageBackoffTest {

  @Test
  void shouldReturnBaseIntervalOnHealthySuccess() {
    // given
    final var backoff =
        new OutageBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10), new Random(1L));

    // when
    final var outcome = backoff.onSuccess();

    // then
    assertThat(backoff.inOutage()).isFalse();
    assertThat(outcome.recovered()).isFalse();
    assertThat(outcome.previousFailures()).isZero();
    assertThat(outcome.nextDelay()).isEqualTo(Duration.ofSeconds(2));
  }

  @Test
  void shouldBackOffExponentiallyWithJitterUntilMaxBackoff() {
    // given
    final var base = Duration.ofSeconds(2);
    final var max = Duration.ofSeconds(10);

    for (long seed = 0; seed < 50; seed++) {
      final var backoff = new OutageBackoff(base, max, new Random(seed));

      // when
      final var f1 = backoff.onFailure();
      final var f2 = backoff.onFailure();
      final var f3 = backoff.onFailure();
      final var f4 = backoff.onFailure();
      final var f5 = backoff.onFailure();

      // then
      assertThat(f1.outageStarted()).isTrue();
      assertThat(f2.outageStarted()).isFalse();
      assertThat(f5.consecutiveFailures()).isEqualTo(5);
      assertJittered(f1.retryDelay(), Duration.ofSeconds(2), max);
      assertJittered(f2.retryDelay(), Duration.ofSeconds(4), max);
      assertJittered(f3.retryDelay(), Duration.ofSeconds(8), max);
      assertJittered(f4.retryDelay(), max, max);
      assertJittered(f5.retryDelay(), max, max);
      assertThat(backoff.inOutage()).isTrue();
    }
  }

  @Test
  void shouldSpreadRetryDelaysAcrossSeeds() {
    // given
    final var delays = new HashSet<Duration>();

    // when
    for (long seed = 0; seed < 50; seed++) {
      final var backoff =
          new OutageBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10), new Random(seed));
      delays.add(backoff.onFailure().retryDelay());
    }

    // then
    assertThat(delays).hasSizeGreaterThan(40);
  }

  @Test
  void shouldResetStateAndReportRecoveryOnceAfterOutage() {
    // given
    final var backoff =
        new OutageBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10), new Random(1L));
    backoff.onFailure();
    backoff.onFailure();
    backoff.onFailure();
    backoff.onFailure();

    // when
    final var recovered = backoff.onSuccess();
    final var subsequent = backoff.onSuccess();

    // then
    assertThat(recovered.recovered()).isTrue();
    assertThat(recovered.previousFailures()).isEqualTo(4);
    assertThat(recovered.nextDelay()).isEqualTo(Duration.ofSeconds(2));
    assertThat(backoff.inOutage()).isFalse();
    assertThat(backoff.consecutiveFailures()).isZero();
    assertThat(subsequent.recovered()).isFalse();
  }

  @Test
  void shouldCapFirstFailureAtMaxBackoffWhenBaseIntervalExceedsMax() {
    // given
    final var backoff =
        new OutageBackoff(Duration.ofMinutes(10), Duration.ofMinutes(1), new Random(1L));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();

    // then
    assertJittered(f1.retryDelay(), Duration.ofMinutes(1), Duration.ofMinutes(1));
    assertJittered(f2.retryDelay(), Duration.ofMinutes(1), Duration.ofMinutes(1));
  }

  @Test
  void shouldCapPostRecoveryFailureAtMaxBackoffWhenBaseIntervalExceedsMax() {
    // given
    final var backoff =
        new OutageBackoff(Duration.ofMinutes(10), Duration.ofMinutes(1), new Random(1L));
    backoff.onFailure();
    final var recovered = backoff.onSuccess();

    // when
    final var nextOutageFailure = backoff.onFailure();

    // then
    assertThat(recovered.recovered()).isTrue();
    assertThat(recovered.nextDelay()).isEqualTo(Duration.ofMinutes(10));
    assertJittered(nextOutageFailure.retryDelay(), Duration.ofMinutes(1), Duration.ofMinutes(1));
  }

  @Test
  void shouldKeepSubMillisecondMaxBackoffInsteadOfTruncatingToZero() {
    // given
    final var backoff =
        new OutageBackoff(Duration.ofMillis(1), Duration.ofNanos(500_000), new Random(1L));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();

    // then
    final var max = Duration.ofNanos(500_000);
    assertJittered(f1.retryDelay(), max, max);
    assertJittered(f2.retryDelay(), max, max);
  }

  @Test
  void shouldDoubleSubMillisecondBaseIntervalUpToMaxBackoff() {
    // given
    final var backoff =
        new OutageBackoff(Duration.ofNanos(200_000), Duration.ofNanos(500_000), new Random(1L));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();
    final var f3 = backoff.onFailure();

    // then
    final var max = Duration.ofNanos(500_000);
    assertJittered(f1.retryDelay(), Duration.ofNanos(200_000), max);
    assertJittered(f2.retryDelay(), Duration.ofNanos(400_000), max);
    assertJittered(f3.retryDelay(), max, max);
  }

  @Test
  void shouldCapDoublingAtMaxBackoffWithoutOverflow() {
    // given
    final var max = Duration.ofSeconds(Long.MAX_VALUE);
    final var backoff =
        new OutageBackoff(Duration.ofSeconds(Long.MAX_VALUE / 2L + 1L), max, new Random(1L));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();

    // then
    assertJittered(f1.retryDelay(), Duration.ofSeconds(Long.MAX_VALUE / 2L + 1L), max);
    assertJittered(f2.retryDelay(), max, max);
  }

  @Test
  void shouldProduceInitialJitterWithinIntervalBounds() {
    // given
    final var rng = new Random(42L);
    final var interval = Duration.ofSeconds(10);

    // when / then
    for (int i = 0; i < 100; i++) {
      final var jitter = OutageBackoff.initialJitter(interval, rng);
      assertThat(jitter).isGreaterThanOrEqualTo(Duration.ZERO).isLessThan(interval);
    }
    assertThat(OutageBackoff.initialJitter(Duration.ofMillis(1), rng)).isEqualTo(Duration.ZERO);
  }

  @Test
  void shouldRejectNonPositiveIntervalForInitialJitter() {
    // given
    final var rng = new Random(42L);

    // when / then
    assertThatThrownBy(() -> OutageBackoff.initialJitter(Duration.ZERO, rng))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectZeroBaseInterval() {
    // given / when / then
    assertThatThrownBy(
            () -> new OutageBackoff(Duration.ZERO, Duration.ofSeconds(1), new Random(1L)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectNegativeMaxBackoff() {
    // given / when / then
    assertThatThrownBy(
            () -> new OutageBackoff(Duration.ofSeconds(1), Duration.ofSeconds(-1), new Random(1L)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /** Asserts {@code actual} lies in {@code [0.8 * nominal, min(1.2 * nominal, max)]}. */
  private static void assertJittered(
      final Duration actual, final Duration nominal, final Duration max) {
    final var fifth = nominal.dividedBy(5L);
    final var upper = nominal.compareTo(max.minus(fifth)) > 0 ? max : nominal.plus(fifth);
    assertThat(actual).isBetween(nominal.minus(fifth), upper);
  }
}
