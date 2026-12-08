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

/** Allows one warning per minute, so a failure that repeats on every request does not flood. */
final class WarnRateLimit {

  static final Duration INTERVAL = Duration.ofMinutes(1);

  private static final long INTERVAL_NANOS = INTERVAL.toNanos();

  private final LongSupplier nanoClock;
  private final AtomicLong lastWarn;

  WarnRateLimit() {
    this(System::nanoTime);
  }

  WarnRateLimit(final LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
    // One interval in the past, so the first failure warns at once.
    lastWarn = new AtomicLong(nanoClock.getAsLong() - INTERVAL_NANOS);
  }

  /** Whether a warning is due; if so, records it, so only one concurrent caller gets true. */
  boolean shouldWarn() {
    final long now = nanoClock.getAsLong();
    final long previous = lastWarn.get();
    return now - previous >= INTERVAL_NANOS && lastWarn.compareAndSet(previous, now);
  }
}
