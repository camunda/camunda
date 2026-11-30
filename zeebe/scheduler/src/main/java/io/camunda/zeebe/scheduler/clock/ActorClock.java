/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.clock;

import io.camunda.zeebe.scheduler.ActorThread;
import java.time.Instant;
import java.time.InstantSource;
import org.jspecify.annotations.Nullable;

public interface ActorClock extends InstantSource {
  boolean update();

  long getTimeMillis();

  long getNanosSinceLastMillisecond();

  long getNanoTime();

  static @Nullable ActorClock current() {
    final ActorThread current = ActorThread.current();
    return current != null ? current.getClock() : null;
  }

  static long currentTimeMillis() {
    final ActorClock clock = current();
    return clock != null ? clock.getTimeMillis() : System.currentTimeMillis();
  }

  /**
   * Returns a source that reads the clock of the calling actor thread, or {@code fallback} when it
   * is called outside an actor thread.
   *
   * <p>Each actor thread caches its own time and only that thread updates it. Read from another
   * thread, an actor clock gives the time of that thread's last update, which falls behind while
   * that thread parks or runs a long task, and behind the timers of the reading thread. A source
   * shared by many actors must therefore not capture one thread's clock.
   */
  static InstantSource currentThreadOr(final InstantSource fallback) {
    return new InstantSource() {
      @Override
      public Instant instant() {
        return Instant.ofEpochMilli(millis());
      }

      @Override
      public long millis() {
        final ActorClock clock = current();
        return clock != null ? clock.getTimeMillis() : fallback.millis();
      }
    };
  }

  static Instant currentInstant() {
    final ActorClock clock = current();
    return clock != null ? clock.instant() : Instant.now();
  }

  @Override
  default Instant instant() {
    return Instant.ofEpochMilli(getTimeMillis());
  }

  @Override
  default long millis() {
    return getTimeMillis();
  }
}
