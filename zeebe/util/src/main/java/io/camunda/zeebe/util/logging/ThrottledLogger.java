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
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.helpers.AbstractLogger;

/**
 * Logger that logs only once per level in every configured interval.
 *
 * <p>Example:
 *
 * <pre>
 * while(condition) {
 *     log.info("repeated log");
 * }
 * </pre>
 *
 * When ThrottledLogger is used, this is not logged in every loop. Instead, it will be logged once
 * in every configured interval.
 *
 * <p>Each log level has its own throttle: a message is only ever suppressed by messages of the same
 * level, so that a frequent debug message or warning cannot hide an error. The throttle of a level
 * is shared by all threads that use the same instance: when several threads log at that level at
 * the same time, exactly one of them wins the interval. Messages of one level still hide each
 * other, so use a separate instance for each use case. A call at a level that the wrapped logger
 * has disabled is ignored: it neither takes the interval nor counts as suppressed.
 *
 * <p>To show that something is still going on, a message that is logged after other calls were
 * suppressed gets a suffix such as {@code [3 suppressed since last log, ongoing for 1m 5s]}. The
 * count covers all calls to this instance at the same level that were suppressed since the last
 * logged message of that level, even across a quiet period. A streak timer starts with the first
 * logged message and is only reset when more than two intervals pass without a logged message; once
 * the streak lasted at least a second, its duration is shown next to the count. A message logged
 * without any suppressed call is left unchanged.
 */
public class ThrottledLogger extends AbstractLogger {

  private static final long serialVersionUID = 1L;

  private final transient Logger log;
  private final transient Map<Level, LogThrottle> throttles = new EnumMap<>(Level.class);

  public ThrottledLogger(final Logger log, final Duration interval) {
    this(log, interval, InstantSource.system());
  }

  ThrottledLogger(final Logger log, final Duration interval, final InstantSource clock) {
    this(log, interval, clock, ReentrantLock::new);
  }

  ThrottledLogger(
      final Logger log,
      final Duration interval,
      final InstantSource clock,
      final Supplier<Lock> locks) {
    this.log = log;
    for (final var level : Level.values()) {
      throttles.put(level, new LogThrottle(interval, clock, locks.get()));
    }
  }

  @Override
  public String getName() {
    return log.getName();
  }

  @Override
  public boolean isTraceEnabled() {
    return log.isTraceEnabled();
  }

  @Override
  public boolean isTraceEnabled(final Marker marker) {
    return log.isTraceEnabled(marker);
  }

  @Override
  public boolean isDebugEnabled() {
    return log.isDebugEnabled();
  }

  @Override
  public boolean isDebugEnabled(final Marker marker) {
    return log.isDebugEnabled(marker);
  }

  @Override
  public boolean isInfoEnabled() {
    return log.isInfoEnabled();
  }

  @Override
  public boolean isInfoEnabled(final Marker marker) {
    return log.isInfoEnabled(marker);
  }

  @Override
  public boolean isWarnEnabled() {
    return log.isWarnEnabled();
  }

  @Override
  public boolean isWarnEnabled(final Marker marker) {
    return log.isWarnEnabled(marker);
  }

  @Override
  public boolean isErrorEnabled() {
    return log.isErrorEnabled();
  }

  @Override
  public boolean isErrorEnabled(final Marker marker) {
    return log.isErrorEnabled(marker);
  }

  @Override
  protected String getFullyQualifiedCallerName() {
    return ThrottledLogger.class.getName();
  }

  /** Called by the base class for every logging method, only when the level is enabled. */
  @Override
  protected void handleNormalizedLoggingCall(
      final Level level,
      final @Nullable Marker marker,
      final String message,
      final Object @Nullable [] arguments,
      final @Nullable Throwable cause) {
    Objects.requireNonNull(throttles.get(level))
        .logIfDue(suffix -> forward(level, marker, message + suffix, arguments, cause));
  }

  private void forward(
      final Level level,
      final @Nullable Marker marker,
      final String message,
      final Object @Nullable [] arguments,
      final @Nullable Throwable cause) {
    var event = log.makeLoggingEventBuilder(level).setCause(cause);
    if (marker != null) {
      event = event.addMarker(marker);
    }
    if (arguments != null) {
      for (final var argument : arguments) {
        event = event.addArgument(argument);
      }
    }
    event.log(message);
  }
}
