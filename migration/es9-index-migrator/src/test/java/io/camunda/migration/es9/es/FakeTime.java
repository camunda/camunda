/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.jspecify.annotations.NonNull;

/**
 * A clock that moves when something sleeps on it, so that polling tests do not wait, and, if it has
 * a step, also every time it is read, which stands for a call that blocks.
 */
public final class FakeTime extends Clock implements Sleeper {

  private final Duration step;
  private Instant now = Instant.EPOCH;

  /** A clock that only moves when something sleeps. */
  public FakeTime() {
    this(Duration.ZERO);
  }

  /** A clock that also moves on by the step every time it is read. */
  public FakeTime(final Duration step) {
    this.step = step;
  }

  @Override
  public void sleep(final @NonNull Duration duration) {
    now = now.plus(duration);
  }

  @Override
  public ZoneId getZone() {
    return ZoneOffset.UTC;
  }

  @Override
  public Clock withZone(final ZoneId zone) {
    return this;
  }

  @Override
  public Instant instant() {
    final var reading = now;
    now = now.plus(step);
    return reading;
  }
}
