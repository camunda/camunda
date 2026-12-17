/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Polls a condition at a fixed interval until it holds or a timeout is spent. */
@NullMarked
public final class Waiter {

  private static final Logger LOG = LoggerFactory.getLogger(Waiter.class);

  private final Duration pollInterval;
  private final Clock clock;
  private final Sleeper sleeper;

  public Waiter(final Duration pollInterval, final Clock clock, final Sleeper sleeper) {
    this.pollInterval = pollInterval;
    this.clock = clock;
    this.sleeper = sleeper;
  }

  /** A waiter that sleeps for real. */
  public static Waiter real(final Duration pollInterval) {
    return new Waiter(pollInterval, Clock.systemUTC(), Sleeper.real());
  }

  /**
   * Polls the probe, once more after each interval, until it reports nothing pending. The probe
   * runs once more when the timeout is spent, so a condition that holds just in time is not missed.
   *
   * @return empty when the condition holds, else what was still pending at the timeout
   */
  public Optional<String> await(final Duration timeout, final Probe probe) throws IOException {
    final var deadline = clock.instant().plus(timeout);
    while (true) {
      final var pending = probe.pending();
      if (pending.isEmpty() || !clock.instant().isBefore(deadline)) {
        return pending;
      }
      LOG.info("waiting: {}", pending.get());
      sleeper.sleep(pollInterval);
    }
  }

  /** Tells why the condition does not hold yet. */
  @FunctionalInterface
  public interface Probe {

    /**
     * @return empty when the condition holds, else the reason it does not hold yet
     */
    Optional<String> pending() throws IOException;
  }
}
