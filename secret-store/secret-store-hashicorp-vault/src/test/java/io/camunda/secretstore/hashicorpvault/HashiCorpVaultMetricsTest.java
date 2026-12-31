/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The token's remaining lifetime, against a clock the test moves. */
final class HashiCorpVaultMetricsTest {

  private static final String REMAINING = "camunda.secret.store.token.remaining";
  private static final long SECOND = 1_000_000_000L;

  private final AtomicLong clock = new AtomicLong(5 * SECOND);
  private final MeterRegistry registry = new SimpleMeterRegistry();
  private final HashiCorpVaultMetrics metrics =
      new HashiCorpVaultMetrics(registry, "the-store", clock::get);

  @Test
  void shouldReportNoValueBeforeTheFirstToken() {
    // when / then: not 0, which would read as a token that has just expired
    assertThat(remaining()).isNaN();
  }

  @Test
  void shouldCountTheLeaseDownFromWhenVaultWasAsked() {
    // given: a lease of 100 seconds, asked for 2 seconds before the answer came
    metrics.tokenLeased(clock.get() - 2 * SECOND, 100);

    // when / then
    assertThat(remaining()).isEqualTo(98.0);
    clock.addAndGet(40 * SECOND);
    assertThat(remaining()).isEqualTo(58.0);
  }

  @Test
  void shouldNotGoBelowZeroOnceTheLeaseIsOver() {
    // given
    metrics.tokenLeased(clock.get(), 10);

    // when
    clock.addAndGet(25 * SECOND);

    // then
    assertThat(remaining()).isZero();
  }

  @Test
  void shouldReportNoValueForATokenThatDoesNotExpireAndForgetTheEarlierLease() {
    // given: a token with a lease, replaced by one that never expires
    metrics.tokenLeased(clock.get(), 10);

    // when
    metrics.tokenLeased(clock.get(), 0);

    // then
    assertThat(remaining()).isNaN();
  }

  @Test
  void shouldReportNoValueOnceClosed() {
    // given
    metrics.tokenLeased(clock.get(), 3600);

    // when
    metrics.markClosed();

    // then
    assertThat(remaining()).isNaN();
  }

  @Test
  void shouldStayFiniteForALeaseOfAnyLengthAndAClockNearItsEnd() {
    // given: a lease that ends past the point where the clock wraps, and a lease no real token has
    clock.set(Long.MAX_VALUE - 5 * SECOND);
    metrics.tokenLeased(clock.get(), Long.MAX_VALUE);

    // when / then: about 31 years, while the clock has not wrapped yet and once it has
    clock.addAndGet(2 * SECOND);
    assertThat(remaining()).isGreaterThan(900_000_000.0).isLessThanOrEqualTo(1_000_000_000.0);
    clock.addAndGet(8 * SECOND);
    assertThat(remaining()).isGreaterThan(900_000_000.0).isLessThanOrEqualTo(1_000_000_000.0);
  }

  private double remaining() {
    return registry.get(REMAINING).tag("store", "the-store").gauge().value();
  }
}
