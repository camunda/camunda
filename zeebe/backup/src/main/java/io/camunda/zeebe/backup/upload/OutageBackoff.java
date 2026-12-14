/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import java.time.Duration;
import java.util.Objects;
import java.util.Random;

/**
 * Pure exponential-backoff and outage-transition tracker for continuous log uploads.
 *
 * <p>Guarantees that a prolonged store outage logs once on entry and once on recovery rather than
 * spamming on every retry. Initial startup ticks are spread across {@code [0, baseInterval)} and
 * each retry delay is jittered by {@code ±20%} (never above {@code maxBackoff}), so partitions
 * across physical tenants neither wake up nor retry after a shared outage in lockstep.
 */
public final class OutageBackoff {

  public static final Duration DEFAULT_MAX_BACKOFF = Duration.ofMinutes(1);

  private final Duration baseInterval;
  private final Duration maxBackoff;
  private final Random random;

  private int consecutiveFailures;
  private Duration currentBackoff;

  public OutageBackoff(final Duration baseInterval, final Duration maxBackoff) {
    this(baseInterval, maxBackoff, new Random());
  }

  public OutageBackoff(
      final Duration baseInterval, final Duration maxBackoff, final Random random) {
    this.baseInterval = requirePositive(baseInterval, "baseInterval");
    this.maxBackoff = requirePositive(maxBackoff, "maxBackoff");
    this.random = Objects.requireNonNull(random, "random");
    currentBackoff = capDelay(baseInterval, maxBackoff);
  }

  /**
   * Computes a uniform initial delay in {@code [0, interval)} to desynchronize periodic upload
   * timers across partitions and physical tenants.
   */
  public static Duration initialJitter(final Duration interval, final Random random) {
    requirePositive(interval, "interval");
    Objects.requireNonNull(random, "random");
    final long millis = interval.toMillis();
    if (millis <= 1L) {
      return Duration.ZERO;
    }
    return Duration.ofMillis(random.nextLong(millis));
  }

  /** Records a successful upload tick and returns the recovery transition and next delay. */
  public SuccessOutcome onSuccess() {
    final int previousFailures = consecutiveFailures;
    consecutiveFailures = 0;
    currentBackoff = capDelay(baseInterval, maxBackoff);
    return new SuccessOutcome(previousFailures > 0, previousFailures, baseInterval);
  }

  /** Records a failed upload attempt and returns whether this entered a new outage + next delay. */
  public FailureOutcome onFailure() {
    final boolean outageStarted = consecutiveFailures == 0;
    consecutiveFailures++;
    final Duration nominalDelay = capDelay(currentBackoff, maxBackoff);
    currentBackoff = doubleCapped(nominalDelay, maxBackoff);
    return new FailureOutcome(
        outageStarted, consecutiveFailures, jitter(nominalDelay, maxBackoff, random));
  }

  public boolean inOutage() {
    return consecutiveFailures > 0;
  }

  public int consecutiveFailures() {
    return consecutiveFailures;
  }

  private static Duration capDelay(final Duration delay, final Duration max) {
    return delay.compareTo(max) > 0 ? max : delay;
  }

  /**
   * Picks a uniform delay in {@code [0.8 * delay, min(1.2 * delay, max)]} with per-mille steps. All
   * {@link Duration} arithmetic stays within {@code max}, so it cannot overflow.
   */
  private static Duration jitter(final Duration delay, final Duration max, final Random random) {
    final Duration fifth = delay.dividedBy(5L);
    final Duration lower = delay.minus(fifth);
    final Duration upper = delay.compareTo(max.minus(fifth)) > 0 ? max : delay.plus(fifth);
    final long permille = random.nextLong(1001L);
    return lower.plus(upper.minus(lower).dividedBy(1000L).multipliedBy(permille));
  }

  /**
   * Doubles {@code delay} at full {@link Duration} precision, so sub-millisecond delays never
   * truncate to zero, and caps it at {@code max} before the doubling could overflow.
   */
  private static Duration doubleCapped(final Duration delay, final Duration max) {
    return delay.compareTo(max.dividedBy(2L)) > 0 ? max : delay.multipliedBy(2L);
  }

  private static Duration requirePositive(final Duration duration, final String name) {
    Objects.requireNonNull(duration, name);
    if (duration.isZero() || duration.isNegative()) {
      throw new IllegalArgumentException("Expected positive " + name + ", got " + duration);
    }
    return duration;
  }

  public record SuccessOutcome(boolean recovered, int previousFailures, Duration nextDelay) {}

  public record FailureOutcome(
      boolean outageStarted, int consecutiveFailures, Duration retryDelay) {}
}
