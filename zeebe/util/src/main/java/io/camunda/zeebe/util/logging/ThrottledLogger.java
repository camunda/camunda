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
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.Marker;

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
public class ThrottledLogger implements Logger {

  private final Logger log;
  private final LogThrottle traceThrottle;
  private final LogThrottle debugThrottle;
  private final LogThrottle infoThrottle;
  private final LogThrottle warnThrottle;
  private final LogThrottle errorThrottle;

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
    final Supplier<LogThrottle> newThrottle = () -> new LogThrottle(interval, clock, locks.get());
    traceThrottle = newThrottle.get();
    debugThrottle = newThrottle.get();
    infoThrottle = newThrottle.get();
    warnThrottle = newThrottle.get();
    errorThrottle = newThrottle.get();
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
  public void trace(final String s) {
    traceThrottle.logIfDue(log.isTraceEnabled(), suffix -> log.trace(s + suffix));
  }

  @Override
  public void trace(final String s, final Object o) {
    traceThrottle.logIfDue(log.isTraceEnabled(), suffix -> log.trace(s + suffix, o));
  }

  @Override
  public void trace(final String s, final Object o, final Object o1) {
    traceThrottle.logIfDue(log.isTraceEnabled(), suffix -> log.trace(s + suffix, o, o1));
  }

  @Override
  public void trace(final String s, final Object... objects) {
    traceThrottle.logIfDue(log.isTraceEnabled(), suffix -> log.trace(s + suffix, objects));
  }

  @Override
  public void trace(final String s, final Throwable throwable) {
    traceThrottle.logIfDue(log.isTraceEnabled(), suffix -> log.trace(s + suffix, throwable));
  }

  @Override
  public boolean isTraceEnabled(final Marker marker) {
    return log.isTraceEnabled(marker);
  }

  @Override
  public void trace(final Marker marker, final String s) {
    traceThrottle.logIfDue(log.isTraceEnabled(marker), suffix -> log.trace(marker, s + suffix));
  }

  @Override
  public void trace(final Marker marker, final String s, final Object o) {
    traceThrottle.logIfDue(log.isTraceEnabled(marker), suffix -> log.trace(marker, s + suffix, o));
  }

  @Override
  public void trace(final Marker marker, final String s, final Object o, final Object o1) {
    traceThrottle.logIfDue(
        log.isTraceEnabled(marker), suffix -> log.trace(marker, s + suffix, o, o1));
  }

  @Override
  public void trace(final Marker marker, final String s, final Object... objects) {
    traceThrottle.logIfDue(
        log.isTraceEnabled(marker), suffix -> log.trace(marker, s + suffix, objects));
  }

  @Override
  public void trace(final Marker marker, final String s, final Throwable throwable) {
    traceThrottle.logIfDue(
        log.isTraceEnabled(marker), suffix -> log.trace(marker, s + suffix, throwable));
  }

  @Override
  public boolean isDebugEnabled() {
    return log.isDebugEnabled();
  }

  @Override
  public void debug(final String s) {
    debugThrottle.logIfDue(log.isDebugEnabled(), suffix -> log.debug(s + suffix));
  }

  @Override
  public void debug(final String s, final Object o) {
    debugThrottle.logIfDue(log.isDebugEnabled(), suffix -> log.debug(s + suffix, o));
  }

  @Override
  public void debug(final String s, final Object o, final Object o1) {
    debugThrottle.logIfDue(log.isDebugEnabled(), suffix -> log.debug(s + suffix, o, o1));
  }

  @Override
  public void debug(final String s, final Object... objects) {
    debugThrottle.logIfDue(log.isDebugEnabled(), suffix -> log.debug(s + suffix, objects));
  }

  @Override
  public void debug(final String s, final Throwable throwable) {
    debugThrottle.logIfDue(log.isDebugEnabled(), suffix -> log.debug(s + suffix, throwable));
  }

  @Override
  public boolean isDebugEnabled(final Marker marker) {
    return log.isDebugEnabled(marker);
  }

  @Override
  public void debug(final Marker marker, final String s) {
    debugThrottle.logIfDue(log.isDebugEnabled(marker), suffix -> log.debug(marker, s + suffix));
  }

  @Override
  public void debug(final Marker marker, final String s, final Object o) {
    debugThrottle.logIfDue(log.isDebugEnabled(marker), suffix -> log.debug(marker, s + suffix, o));
  }

  @Override
  public void debug(final Marker marker, final String s, final Object o, final Object o1) {
    debugThrottle.logIfDue(
        log.isDebugEnabled(marker), suffix -> log.debug(marker, s + suffix, o, o1));
  }

  @Override
  public void debug(final Marker marker, final String s, final Object... objects) {
    debugThrottle.logIfDue(
        log.isDebugEnabled(marker), suffix -> log.debug(marker, s + suffix, objects));
  }

  @Override
  public void debug(final Marker marker, final String s, final Throwable throwable) {
    debugThrottle.logIfDue(
        log.isDebugEnabled(marker), suffix -> log.debug(marker, s + suffix, throwable));
  }

  @Override
  public boolean isInfoEnabled() {
    return log.isInfoEnabled();
  }

  @Override
  public void info(final String s) {
    infoThrottle.logIfDue(log.isInfoEnabled(), suffix -> log.info(s + suffix));
  }

  @Override
  public void info(final String s, final Object o) {
    infoThrottle.logIfDue(log.isInfoEnabled(), suffix -> log.info(s + suffix, o));
  }

  @Override
  public void info(final String s, final Object o, final Object o1) {
    infoThrottle.logIfDue(log.isInfoEnabled(), suffix -> log.info(s + suffix, o, o1));
  }

  @Override
  public void info(final String s, final Object... objects) {
    infoThrottle.logIfDue(log.isInfoEnabled(), suffix -> log.info(s + suffix, objects));
  }

  @Override
  public void info(final String s, final Throwable throwable) {
    infoThrottle.logIfDue(log.isInfoEnabled(), suffix -> log.info(s + suffix, throwable));
  }

  @Override
  public boolean isInfoEnabled(final Marker marker) {
    return log.isInfoEnabled(marker);
  }

  @Override
  public void info(final Marker marker, final String s) {
    infoThrottle.logIfDue(log.isInfoEnabled(marker), suffix -> log.info(marker, s + suffix));
  }

  @Override
  public void info(final Marker marker, final String s, final Object o) {
    infoThrottle.logIfDue(log.isInfoEnabled(marker), suffix -> log.info(marker, s + suffix, o));
  }

  @Override
  public void info(final Marker marker, final String s, final Object o, final Object o1) {
    infoThrottle.logIfDue(log.isInfoEnabled(marker), suffix -> log.info(marker, s + suffix, o, o1));
  }

  @Override
  public void info(final Marker marker, final String s, final Object... objects) {
    infoThrottle.logIfDue(
        log.isInfoEnabled(marker), suffix -> log.info(marker, s + suffix, objects));
  }

  @Override
  public void info(final Marker marker, final String s, final Throwable throwable) {
    infoThrottle.logIfDue(
        log.isInfoEnabled(marker), suffix -> log.info(marker, s + suffix, throwable));
  }

  @Override
  public boolean isWarnEnabled() {
    return log.isWarnEnabled();
  }

  @Override
  public void warn(final String s) {
    warnThrottle.logIfDue(log.isWarnEnabled(), suffix -> log.warn(s + suffix));
  }

  @Override
  public void warn(final String s, final Object o) {
    warnThrottle.logIfDue(log.isWarnEnabled(), suffix -> log.warn(s + suffix, o));
  }

  @Override
  public void warn(final String s, final Object... objects) {
    warnThrottle.logIfDue(log.isWarnEnabled(), suffix -> log.warn(s + suffix, objects));
  }

  @Override
  public void warn(final String s, final Object o, final Object o1) {
    warnThrottle.logIfDue(log.isWarnEnabled(), suffix -> log.warn(s + suffix, o, o1));
  }

  @Override
  public void warn(final String s, final Throwable throwable) {
    warnThrottle.logIfDue(log.isWarnEnabled(), suffix -> log.warn(s + suffix, throwable));
  }

  @Override
  public boolean isWarnEnabled(final Marker marker) {
    return log.isWarnEnabled(marker);
  }

  @Override
  public void warn(final Marker marker, final String s) {
    warnThrottle.logIfDue(log.isWarnEnabled(marker), suffix -> log.warn(marker, s + suffix));
  }

  @Override
  public void warn(final Marker marker, final String s, final Object o) {
    warnThrottle.logIfDue(log.isWarnEnabled(marker), suffix -> log.warn(marker, s + suffix, o));
  }

  @Override
  public void warn(final Marker marker, final String s, final Object o, final Object o1) {
    warnThrottle.logIfDue(log.isWarnEnabled(marker), suffix -> log.warn(marker, s + suffix, o, o1));
  }

  @Override
  public void warn(final Marker marker, final String s, final Object... objects) {
    warnThrottle.logIfDue(
        log.isWarnEnabled(marker), suffix -> log.warn(marker, s + suffix, objects));
  }

  @Override
  public void warn(final Marker marker, final String s, final Throwable throwable) {
    warnThrottle.logIfDue(
        log.isWarnEnabled(marker), suffix -> log.warn(marker, s + suffix, throwable));
  }

  @Override
  public boolean isErrorEnabled() {
    return log.isErrorEnabled();
  }

  @Override
  public void error(final String s) {
    errorThrottle.logIfDue(log.isErrorEnabled(), suffix -> log.error(s + suffix));
  }

  @Override
  public void error(final String s, final Object o) {
    errorThrottle.logIfDue(log.isErrorEnabled(), suffix -> log.error(s + suffix, o));
  }

  @Override
  public void error(final String s, final Object o, final Object o1) {
    errorThrottle.logIfDue(log.isErrorEnabled(), suffix -> log.error(s + suffix, o, o1));
  }

  @Override
  public void error(final String s, final Object... objects) {
    errorThrottle.logIfDue(log.isErrorEnabled(), suffix -> log.error(s + suffix, objects));
  }

  @Override
  public void error(final String s, final Throwable throwable) {
    errorThrottle.logIfDue(log.isErrorEnabled(), suffix -> log.error(s + suffix, throwable));
  }

  @Override
  public boolean isErrorEnabled(final Marker marker) {
    return log.isErrorEnabled(marker);
  }

  @Override
  public void error(final Marker marker, final String s) {
    errorThrottle.logIfDue(log.isErrorEnabled(marker), suffix -> log.error(marker, s + suffix));
  }

  @Override
  public void error(final Marker marker, final String s, final Object o) {
    errorThrottle.logIfDue(log.isErrorEnabled(marker), suffix -> log.error(marker, s + suffix, o));
  }

  @Override
  public void error(final Marker marker, final String s, final Object o, final Object o1) {
    errorThrottle.logIfDue(
        log.isErrorEnabled(marker), suffix -> log.error(marker, s + suffix, o, o1));
  }

  @Override
  public void error(final Marker marker, final String s, final Object... objects) {
    errorThrottle.logIfDue(
        log.isErrorEnabled(marker), suffix -> log.error(marker, s + suffix, objects));
  }

  @Override
  public void error(final Marker marker, final String s, final Throwable throwable) {
    errorThrottle.logIfDue(
        log.isErrorEnabled(marker), suffix -> log.error(marker, s + suffix, throwable));
  }
}
