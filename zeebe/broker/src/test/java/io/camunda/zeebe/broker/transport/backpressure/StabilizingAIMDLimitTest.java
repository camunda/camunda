/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.backpressure;

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.concurrency.limits.Limit;
import io.camunda.zeebe.broker.system.configuration.backpressure.LimitCfg;
import io.camunda.zeebe.logstreams.impl.flowcontrol.StabilizingAIMDLimit;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class StabilizingAIMDLimitTest {

  private StabilizingAIMDLimit limit;

  @BeforeEach
  public void setup() {
    limit =
        StabilizingAIMDLimit.newBuilder()
            .initialLimit(10)
            .minLimit(5)
            .maxLimit(100)
            .expectedRTT(1, TimeUnit.SECONDS)
            .build();
  }

  @Test
  void shouldIncreaseLimitOnLowerRtt() {
    // when
    limit.onSample(0, TimeUnit.MILLISECONDS.toNanos(1), 9, false);
    // then
    assertThat(limit.getLimit()).isEqualTo(11);
  }

  @Test
  void shouldNotIncreaseLimitWhenLowInflight() {
    // when
    limit.onSample(0, TimeUnit.MILLISECONDS.toNanos(1), 2, false);
    // then
    assertThat(limit.getLimit()).isEqualTo(10);
  }

  @Test
  void shouldDecreaseLimitOnHigherRtt() {
    // when
    limit.onSample(0, TimeUnit.SECONDS.toNanos(2), 9, false);
    // then
    assertThat(limit.getLimit()).isEqualTo(9);
  }

  @Test
  void shouldNotDecreaseLimitWhenInflightGreaterThanLimit() {
    // when
    limit.onSample(0, TimeUnit.SECONDS.toNanos(2), 11, false);
    // then
    assertThat(limit.getLimit()).isEqualTo(10);
  }

  @Test
  void shouldRecoverToInitialLimitThenResumeAdditiveGrowth() {
    // given
    final var cfg = new LimitCfg();
    cfg.getAimd().setInitialLimit(80);
    cfg.getAimd().setBackoffRatio(0.5);
    final var windowed = cfg.buildLimit();
    windowed.onSample(0, 1_000_000, 1, false);
    window(windowed, 1, 300);
    window(windowed, 2, 300);
    assertThat(windowed.getLimit()).isEqualTo(20);

    // when
    window(windowed, 3, 20);
    // then
    assertThat(windowed.getLimit()).isEqualTo(40);

    // when
    window(windowed, 4, 20);
    // then
    assertThat(windowed.getLimit()).isEqualTo(80);

    // when
    window(windowed, 5, 20);
    // then
    assertThat(windowed.getLimit()).isEqualTo(81);
  }

  @ParameterizedTest
  @CsvSource({
    "90, 99, false, 100",
    "90, 100, false, 91",
    "89, 20, false, 91",
    "91, 20, false, 91",
    "44, 20, false, 90",
    "90, 20, true, 81",
    "90, 201, false, 81",
    "91, 201, false, 90"
  })
  void shouldOnlyAccelerateFastFullWindowsAfterBackoff(
      final int peak, final int rttMillis, final boolean didDrop, final int expected) {
    // given
    final var windowed =
        StabilizingAIMDLimit.newBuilder()
            .windowedSamples(true)
            .expectedRTT(200, TimeUnit.MILLISECONDS)
            .build();
    windowed.onSample(0, TimeUnit.MILLISECONDS.toNanos(300), 100, false);

    // when
    windowed.onSample(0, TimeUnit.MILLISECONDS.toNanos(rttMillis), peak, didDrop);

    // then
    assertThat(windowed.getLimit()).isEqualTo(expected);
  }

  @Test
  void shouldKeepPerRequestGrowthAdditiveAfterBackoff() {
    // given
    final var cfg = new LimitCfg();
    cfg.setUseWindowed(false);
    final var perRequest = cfg.buildLimit();
    perRequest.onSample(0, TimeUnit.MILLISECONDS.toNanos(300), 100, false);

    // when
    perRequest.onSample(0, TimeUnit.MILLISECONDS.toNanos(20), 90, false);

    // then
    assertThat(perRequest.getLimit()).isEqualTo(91);
  }

  private static void window(final Limit limit, final int index, final int rttMillis) {
    final long end = TimeUnit.MILLISECONDS.toNanos(index * 1100L);
    final long rtt = TimeUnit.MILLISECONDS.toNanos(rttMillis);
    final int peak = limit.getLimit();
    for (int i = 0; i < 10; i++) {
      limit.onSample(end - rtt - TimeUnit.MILLISECONDS.toNanos(200), rtt, i + 1, false);
    }
    limit.onSample(end - rtt, rtt, peak, false);
  }

  @Test
  void shouldNotIncreaseLimitMoreThanMax() {
    for (int i = 0; i < 10000; i++) {
      limit.onSample(i, TimeUnit.MILLISECONDS.toNanos(1), Math.max(i, 10), false);
    }
    assertThat(limit.getLimit()).isEqualTo(100);
  }

  @Test
  void shouldNotDecreaseLimitBelowMin() {
    for (int i = 0; i < 1000; i++) {
      limit.onSample(0, TimeUnit.SECONDS.toNanos(10), 1, true);
    }
    assertThat(limit.getLimit()).isEqualTo(5);
  }
}
