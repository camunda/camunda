/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

final class WarnRateLimitTest {

  private final AtomicLong now = new AtomicLong(1_000);
  private final WarnRateLimit warnings = new WarnRateLimit(now::get);

  @Test
  void shouldWarnOnTheFirstCall() {
    // when / then
    assertThat(warnings.shouldWarn()).isTrue();
  }

  @Test
  void shouldNotWarnAgainWithinTheInterval() {
    // given
    warnings.shouldWarn();

    // when
    now.addAndGet(WarnRateLimit.INTERVAL.toNanos() - 1);

    // then
    assertThat(warnings.shouldWarn()).isFalse();
  }

  @Test
  void shouldWarnAgainOnceTheIntervalHasPassed() {
    // given
    warnings.shouldWarn();

    // when
    now.addAndGet(WarnRateLimit.INTERVAL.toNanos());

    // then
    assertThat(warnings.shouldWarn()).isTrue();
  }

  @Test
  void shouldLetOnlyOneOfManyConcurrentCallersWarn() throws Exception {
    // given callers that all start at the same moment
    final int callers = 16;
    final var start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(callers)) {
      final var results =
          IntStream.range(0, callers)
              .mapToObj(
                  i ->
                      executor.submit(
                          () -> {
                            start.await();
                            return warnings.shouldWarn();
                          }))
              .toList();

      // when
      start.countDown();

      // then
      final var warned = new ArrayList<Boolean>();
      for (final var result : results) {
        warned.add(result.get(10, TimeUnit.SECONDS));
      }
      assertThat(warned).containsOnlyOnce(true);
    }
  }
}
