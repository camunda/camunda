/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.clock;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import java.time.Instant;
import java.time.InstantSource;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class ActorClockTest {

  private static final InstantSource FALLBACK = InstantSource.fixed(Instant.ofEpochMilli(42));

  @AutoClose
  private final ActorScheduler scheduler =
      ActorScheduler.newActorScheduler()
          .setCpuBoundActorThreadCount(2)
          .setIoBoundActorThreadCount(0)
          .build();

  @BeforeEach
  void startScheduler() {
    scheduler.start();
  }

  @Test
  void shouldReadClockOfCallingActorThread() {
    // given - a source created on another thread, as a partition's stream clock
    final var source = ActorClock.currentThreadOr(FALLBACK);
    final var actor = new Actor() {};
    scheduler.submitActor(actor).join();

    // when - an actor reads it, within one job of its thread
    final long[] times =
        actor
            .call(() -> new long[] {source.millis(), ActorClock.current().getTimeMillis()})
            .join(10, TimeUnit.SECONDS);

    // then - it gets its own thread's time, which its timers are measured on
    assertThat(times[0]).isEqualTo(times[1]).isNotEqualTo(42);
  }

  @Test
  void shouldReadFallbackOutsideActorThread() {
    // given
    final var source = ActorClock.currentThreadOr(FALLBACK);

    // when
    final long millis = source.millis();

    // then
    assertThat(millis).isEqualTo(42);
    assertThat(source.instant()).isEqualTo(Instant.ofEpochMilli(42));
  }
}
