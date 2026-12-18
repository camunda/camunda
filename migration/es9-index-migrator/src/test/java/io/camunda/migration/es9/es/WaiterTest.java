/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class WaiterTest {

  private final FakeTime time = new FakeTime();
  private final Waiter waiter = new Waiter(Duration.ofSeconds(1), time, time);
  private final AtomicInteger polls = new AtomicInteger();

  @Test
  void shouldReturnAtOnceWhenTheConditionHolds() throws IOException {
    // when
    final var pending =
        waiter.await(
            Duration.ofSeconds(3),
            () -> {
              polls.incrementAndGet();
              return Optional.empty();
            });

    // then
    assertThat(pending).isEmpty();
    assertThat(polls).hasValue(1);
    assertThat(time.instant()).isEqualTo(Instant.EPOCH);
  }

  @Test
  void shouldPollAtTheIntervalUntilTheConditionHolds() throws IOException {
    // when
    final var pending =
        waiter.await(
            Duration.ofSeconds(10),
            () -> polls.incrementAndGet() < 3 ? Optional.of("not yet") : Optional.empty());

    // then
    assertThat(pending).isEmpty();
    assertThat(polls).hasValue(3);
    assertThat(time.instant()).isEqualTo(Instant.EPOCH.plusSeconds(2));
  }

  @Test
  void shouldReturnWhatIsPendingWhenTheTimeoutIsSpent() throws IOException {
    // when
    final var pending =
        waiter.await(
            Duration.ofSeconds(3), () -> Optional.of("still busy " + polls.incrementAndGet()));

    // then: polls at 0 s, 1 s, 2 s and 3 s
    assertThat(pending).contains("still busy 4");
    assertThat(polls).hasValue(4);
  }

  @Test
  void shouldCutTheLastSleepShortSoThatTheLastPollRunsAtTheTimeout() throws IOException {
    // given: the interval does not divide the timeout
    final var twoSeconds = new Waiter(Duration.ofSeconds(2), time, time);

    // when
    final var pending =
        twoSeconds.await(
            Duration.ofSeconds(3), () -> Optional.of("still busy " + polls.incrementAndGet()));

    // then: polls at 0 s, 2 s and 3 s, and never after the timeout
    assertThat(pending).contains("still busy 3");
    assertThat(time.instant()).isEqualTo(Instant.EPOCH.plusSeconds(3));
  }

  @Test
  void shouldNotMissAConditionThatHoldsAtTheTimeout() throws IOException {
    // when
    final var pending =
        waiter.await(
            Duration.ofSeconds(3),
            () -> polls.incrementAndGet() < 4 ? Optional.of("not yet") : Optional.empty());

    // then
    assertThat(pending).isEmpty();
  }
}
