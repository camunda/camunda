/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Allows one warning per minute for each subject, so a failure that repeats on every request does
 * not fill the log. The state is shared by the JVM and bounded.
 */
final class WarnRateLimit {

  static final int MAX_TRACKED_SUBJECTS = 256;

  private static final long WARN_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
  private static final Map<String, AtomicLong> LAST_WARN_NANOS = new ConcurrentHashMap<>();
  private static final Object LOCK = new Object();

  private WarnRateLimit() {}

  /**
   * Returns when the subject last warned, adding it if it is new. New subjects are added under a
   * lock, so the map never grows past {@link #MAX_TRACKED_SUBJECTS}. When the map is full it is
   * cleared, so a subject that keeps failing may warn a second time within the same minute.
   */
  private static AtomicLong trackedSubject(final String subject, final long now) {
    final var tracked = LAST_WARN_NANOS.get(subject);
    if (tracked != null) {
      return tracked;
    }
    synchronized (LOCK) {
      removeIdleSubjects(now);
      if (LAST_WARN_NANOS.size() >= MAX_TRACKED_SUBJECTS) {
        LAST_WARN_NANOS.clear();
      }
      return LAST_WARN_NANOS.computeIfAbsent(
          subject, key -> new AtomicLong(now - WARN_INTERVAL_NANOS - 1));
    }
  }

  /**
   * Drops each subject whose last warning is older than the interval. Such a subject permits a
   * warning at once, so its entry holds no information.
   */
  static void removeIdleSubjects(final long now) {
    LAST_WARN_NANOS.values().removeIf(lastWarn -> now - lastWarn.get() >= WARN_INTERVAL_NANOS);
  }

  /** The number of subjects the rate limit holds state for. */
  static int trackedSubjectCount() {
    return LAST_WARN_NANOS.size();
  }

  /** Whether a warning for {@code subject} is due, and if so, records it as written. */
  static boolean shouldWarn(final String subject) {
    final long now = System.nanoTime();
    final var lastWarn = trackedSubject(subject, now);
    final long previous = lastWarn.get();
    return now - previous >= WARN_INTERVAL_NANOS && lastWarn.compareAndSet(previous, now);
  }
}
