/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.logging;

import java.time.Duration;
import java.time.InstantSource;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import net.jcip.annotations.GuardedBy;

/**
 * Lets one message through per interval and counts the ones it holds back.
 *
 * <p>Suppressed calls do not take the lock, so that callers which are throttled most of the time do
 * not contend with each other. Deciding to log a message takes the lock without ever waiting for
 * it: if another thread holds it, that thread is deciding for the same interval, and the call is
 * suppressed. The lock is never held while logging.
 */
final class LogThrottle {

  /** A streak ends when nothing is logged for longer than this many intervals. */
  private static final int STREAK_GAP_IN_INTERVALS = 2;

  private static final Duration MIN_REPORTED_STREAK = Duration.ofSeconds(1);
  private static final long NEVER_LOGGED = 0;

  private final LongAdder suppressedCalls = new LongAdder();
  private final long intervalMillis;
  private final InstantSource clock;
  private final Lock lock;

  // written while holding the lock, read without it to suppress calls
  private volatile long lastLogTime = NEVER_LOGGED;

  @GuardedBy("lock")
  private long streakStartTime;

  LogThrottle(final Duration interval, final InstantSource clock, final Lock lock) {
    intervalMillis = interval.toMillis();
    this.clock = clock;
    this.lock = lock;
  }

  /**
   * Runs the message if its level is enabled and the interval has passed, giving it the suffix to
   * append. A call at a disabled level is ignored.
   */
  void logIfDue(final boolean levelEnabled, final Consumer<String> message) {
    if (levelEnabled) {
      claimInterval().ifPresentOrElse(message, suppressedCalls::increment);
    }
  }

  /** The suffix for the message if this call wins the interval, empty if it is suppressed. */
  private Optional<String> claimInterval() {
    final var now = clock.millis();
    if (isWithinInterval(now) || !lock.tryLock()) {
      return Optional.empty();
    }

    try {
      // another thread may have logged between the first check and taking the lock
      return isWithinInterval(now) ? Optional.empty() : Optional.of(startInterval(now));
    } finally {
      lock.unlock();
    }
  }

  private boolean isWithinInterval(final long now) {
    return now - lastLogTime < intervalMillis;
  }

  @GuardedBy("lock")
  private String startInterval(final long now) {
    if (startsStreak(now)) {
      streakStartTime = now;
    }
    // drain the count before publishing the new log time: calls suppressed by this message belong
    // to the next one
    final var suppressed = suppressedCalls.sumThenReset();
    lastLogTime = now;
    return suppressed == 0 ? "" : suffix(suppressed, Duration.ofMillis(now - streakStartTime));
  }

  private boolean startsStreak(final long now) {
    return lastLogTime == NEVER_LOGGED
        || now - lastLogTime > STREAK_GAP_IN_INTERVALS * intervalMillis;
  }

  private static String suffix(final long suppressed, final Duration streak) {
    final var ongoing =
        streak.compareTo(MIN_REPORTED_STREAK) < 0 ? "" : ", ongoing for " + formatDuration(streak);
    return " [" + suppressed + " suppressed since last log" + ongoing + "]";
  }

  private static String formatDuration(final Duration duration) {
    if (duration.toMinutes() < 1) {
      return duration.toSeconds() + "s";
    }
    if (duration.toHours() < 1) {
      return duration.toMinutes() + "m " + duration.toSecondsPart() + "s";
    }
    return duration.toHours() + "h " + duration.toMinutesPart() + "m";
  }
}
