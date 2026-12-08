/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Allows one warning per minute, so a failure that repeats on every request does not fill the log.
 * Each JWK Set source and each background refresh listener holds its own.
 */
final class WarnRateLimit {

  static final Duration INTERVAL = Duration.ofMinutes(1);

  private static final long INTERVAL_NANOS = INTERVAL.toNanos();

  private final LongSupplier nanoClock;
  private final AtomicLong lastWarn;

  WarnRateLimit() {
    this(System::nanoTime);
  }

  /** For tests, which advance the clock instead of waiting. */
  WarnRateLimit(final LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
    // One interval in the past, so the first failure warns at once.
    lastWarn = new AtomicLong(nanoClock.getAsLong() - INTERVAL_NANOS);
  }

  /**
   * Whether a warning is due, and if so, records it as written. Only one concurrent caller wins.
   */
  boolean shouldWarn() {
    final long now = nanoClock.getAsLong();
    final long previous = lastWarn.get();
    return now - previous >= INTERVAL_NANOS && lastWarn.compareAndSet(previous, now);
  }
}
