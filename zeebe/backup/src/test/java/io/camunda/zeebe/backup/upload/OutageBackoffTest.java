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
import java.util.Random;
import org.junit.jupiter.api.Test;

final class OutageBackoffTest {

  @Test
  void shouldReturnBaseIntervalOnHealthySuccess() {
    // given
    final var backoff = new OutageBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10));

    // when
    final var outcome = backoff.onSuccess();

    // then
    assertThat(backoff.inOutage()).isFalse();
    assertThat(outcome.recovered()).isFalse();
    assertThat(outcome.previousFailures()).isZero();
    assertThat(outcome.nextDelay()).isEqualTo(Duration.ofSeconds(2));
  }

  @Test
  void shouldBackOffExponentiallyUntilMaxBackoff() {
    // given
    final var backoff = new OutageBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();
    final var f3 = backoff.onFailure();
    final var f4 = backoff.onFailure();

    // then
    assertThat(f1.outageStarted()).isTrue();
    assertThat(f1.consecutiveFailures()).isEqualTo(1);
    assertThat(f1.retryDelay()).isEqualTo(Duration.ofSeconds(2));

    assertThat(f2.outageStarted()).isFalse();
    assertThat(f2.consecutiveFailures()).isEqualTo(2);
    assertThat(f2.retryDelay()).isEqualTo(Duration.ofSeconds(4));

    assertThat(f3.outageStarted()).isFalse();
    assertThat(f3.consecutiveFailures()).isEqualTo(3);
    assertThat(f3.retryDelay()).isEqualTo(Duration.ofSeconds(8));

    assertThat(f4.outageStarted()).isFalse();
    assertThat(f4.consecutiveFailures()).isEqualTo(4);
    assertThat(f4.retryDelay()).isEqualTo(Duration.ofSeconds(10));
    assertThat(backoff.inOutage()).isTrue();
  }

  @Test
  void shouldResetStateAndReportRecoveryOnceAfterOutage() {
    // given
    final var backoff = new OutageBackoff(Duration.ofSeconds(2), Duration.ofSeconds(10));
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
    final var backoff = new OutageBackoff(Duration.ofMinutes(10), Duration.ofMinutes(1));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();

    // then
    assertThat(f1.retryDelay()).isEqualTo(Duration.ofMinutes(1));
    assertThat(f2.retryDelay()).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void shouldCapPostRecoveryFailureAtMaxBackoffWhenBaseIntervalExceedsMax() {
    // given
    final var backoff = new OutageBackoff(Duration.ofMinutes(10), Duration.ofMinutes(1));
    backoff.onFailure();
    final var recovered = backoff.onSuccess();

    // when
    final var nextOutageFailure = backoff.onFailure();

    // then
    assertThat(recovered.recovered()).isTrue();
    assertThat(recovered.nextDelay()).isEqualTo(Duration.ofMinutes(10));
    assertThat(nextOutageFailure.retryDelay()).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void shouldKeepSubMillisecondMaxBackoffInsteadOfTruncatingToZero() {
    // given
    final var backoff = new OutageBackoff(Duration.ofMillis(1), Duration.ofNanos(500_000));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();

    // then
    assertThat(f1.retryDelay()).isEqualTo(Duration.ofNanos(500_000));
    assertThat(f2.retryDelay()).isEqualTo(Duration.ofNanos(500_000));
  }

  @Test
  void shouldDoubleSubMillisecondBaseIntervalUpToMaxBackoff() {
    // given
    final var backoff = new OutageBackoff(Duration.ofNanos(200_000), Duration.ofNanos(500_000));

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();
    final var f3 = backoff.onFailure();

    // then
    assertThat(f1.retryDelay()).isEqualTo(Duration.ofNanos(200_000));
    assertThat(f2.retryDelay()).isEqualTo(Duration.ofNanos(400_000));
    assertThat(f3.retryDelay()).isEqualTo(Duration.ofNanos(500_000));
  }

  @Test
  void shouldCapDoublingAtMaxBackoffWithoutOverflow() {
    // given
    final var max = Duration.ofSeconds(Long.MAX_VALUE);
    final var backoff = new OutageBackoff(Duration.ofSeconds(Long.MAX_VALUE / 2L + 1L), max);

    // when
    final var f1 = backoff.onFailure();
    final var f2 = backoff.onFailure();

    // then
    assertThat(f1.retryDelay()).isEqualTo(Duration.ofSeconds(Long.MAX_VALUE / 2L + 1L));
    assertThat(f2.retryDelay()).isEqualTo(max);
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
    assertThatThrownBy(() -> new OutageBackoff(Duration.ZERO, Duration.ofSeconds(1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectNegativeMaxBackoff() {
    // given / when / then
    assertThatThrownBy(() -> new OutageBackoff(Duration.ofSeconds(1), Duration.ofSeconds(-1)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
