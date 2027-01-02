/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The token's remaining lifetime, against a clock the test moves. */
final class HashiCorpVaultMetricsTest {

  private static final String SIGNIN_FAILURES = "camunda.secret.store.signin.failures";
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
    // given: a scrape that holds the gauge, as one that began before the close would
    metrics.tokenLeased(clock.get(), 3600);
    final var gauge = registry.get(REMAINING).tag("store", "the-store").gauge();
    assertThat(gauge.value()).isEqualTo(3600.0);

    // when
    metrics.close();

    // then
    assertThat(gauge.value()).isNaN();
  }

  @Test
  void shouldRemoveItsMetersFromTheRegistryOnClose() {
    // given
    assertThat(registry.getMeters()).as("the three meters of the store, before").hasSize(3);

    // when
    metrics.close();

    // then
    assertThat(registry.getMeters()).as("meters left after close").isEmpty();
  }

  @Test
  void shouldKeepTheMetersOfAnotherStoreOnClose() {
    // given: a second store in the same registry, which has counted a failure
    final var other = new HashiCorpVaultMetrics(registry, "another-store", clock::get);
    other.signInFailed();

    // when
    metrics.close();

    // then: its three meters are still there, and its counter still counts
    assertThat(registry.getMeters()).hasSize(3);
    other.signInFailed();
    assertThat(
            registry
                .get("camunda.secret.store.signin.failures")
                .tag("store", "another-store")
                .counter()
                .count())
        .isEqualTo(2.0);
  }

  @Test
  void shouldNotRemoveTheMetersOfAStoreRegisteredSinceWhenClosedAgain() {
    // given: closed, and then a store with the same id registered its meters in the registry
    metrics.close();
    final var replacement = new HashiCorpVaultMetrics(registry, "the-store", clock::get);
    replacement.signInFailed();

    // when
    metrics.close();

    // then
    assertThat(registry.getMeters()).as("meters of the replacement").hasSize(3);
    assertThat(registry.get(SIGNIN_FAILURES).tag("store", "the-store").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void shouldNotFailWhenClosedAgain() {
    // given
    metrics.close();

    // when / then
    assertThatCode(metrics::close).doesNotThrowAnyException();
    assertThat(registry.getMeters()).isEmpty();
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
