/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreMetricsDoc;
import io.camunda.secretstore.SecretStoreMetricsDoc.SecretStoreKeyNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The meters of one HashiCorp Vault store, tagged with its id and type. The physical tenant tag
 * comes from the registry the store is given, see {@link SecretStoreMetricsDoc}. {@link #close()}
 * removes them from that registry.
 */
final class HashiCorpVaultMetrics {

  static final String STORE_TYPE = "hashicorp-vault";

  // a lease beyond this is no more than "very long", and keeps the arithmetic far from overflow
  private static final long MAX_LEASE_SECONDS = 1_000_000_000L;
  private static final double NANOS_PER_SECOND = 1_000_000_000d;

  private final LongSupplier nanoTime;
  private final MeterRegistry registry;
  private final Counter signInFailures;
  private final Counter renewalFailures;
  private final Gauge tokenRemaining;

  // the end of the token's lease on the System.nanoTime() clock, none before the first token, after
  // one that does not expire, and once closed. Immutable, so the scrape thread reads it whole
  private volatile @Nullable Deadline deadline;
  private volatile boolean closed;

  HashiCorpVaultMetrics(final MeterRegistry registry, final String storeId) {
    this(registry, storeId, System::nanoTime);
  }

  /**
   * @param nanoTime what the gauge reads to tell how much of the lease is left: a test's clock
   */
  HashiCorpVaultMetrics(
      final MeterRegistry registry, final String storeId, final LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
    this.registry = registry;
    final var meter = SecretStoreMetricsDoc.SIGNIN_FAILURES;
    signInFailures =
        Counter.builder(meter.getName())
            .description(meter.getDescription())
            .tag(SecretStoreKeyNames.STORE.asString(), storeId)
            .tag(SecretStoreKeyNames.STORE_TYPE.asString(), STORE_TYPE)
            .register(registry);
    final var renewal = SecretStoreMetricsDoc.TOKEN_RENEWAL_FAILURES;
    renewalFailures =
        Counter.builder(renewal.getName())
            .description(renewal.getDescription())
            .tag(SecretStoreKeyNames.STORE.asString(), storeId)
            .tag(SecretStoreKeyNames.STORE_TYPE.asString(), STORE_TYPE)
            .register(registry);
    final var remaining = SecretStoreMetricsDoc.TOKEN_REMAINING;
    // the session holds this object, so the registry's weak reference lives as long as the store
    tokenRemaining =
        Gauge.builder(remaining.getName(), this, HashiCorpVaultMetrics::remainingSeconds)
            .description(remaining.getDescription())
            .baseUnit(remaining.getBaseUnit())
            .tag(SecretStoreKeyNames.STORE.asString(), storeId)
            .tag(SecretStoreKeyNames.STORE_TYPE.asString(), STORE_TYPE)
            .register(registry);
  }

  /** For a session that nobody scrapes: the meters exist, in a registry that is thrown away. */
  static HashiCorpVaultMetrics unpublished() {
    return new HashiCorpVaultMetrics(new SimpleMeterRegistry(), "default");
  }

  /** One attempt to sign in failed, also one that was held back without asking Vault. */
  void signInFailed() {
    signInFailures.increment();
  }

  /** The renewal of the token failed, or answered without a TTL, so the store signs in again. */
  void renewalFailed() {
    renewalFailures.increment();
  }

  /**
   * The token the store holds is valid for {@code leaseSeconds} from {@code startedNanos}, the
   * {@code System.nanoTime()} reading from before it asked Vault: the answer cannot have been given
   * earlier, so the gauge never claims more time than the token has. A lease of 0 or less is a
   * token that does not expire, which also replaces the lease of an earlier token.
   */
  void tokenLeased(final long startedNanos, final long leaseSeconds) {
    deadline =
        leaseSeconds <= 0
            ? null
            : new Deadline(
                startedNanos + Math.min(leaseSeconds, MAX_LEASE_SECONDS) * 1_000_000_000L);
  }

  /**
   * The store is closed: it holds no token any more, and its meters are removed from the registry,
   * so that no series is left behind. Counting afterwards is harmless, as a removed meter only
   * keeps its own count. Closing again does nothing: a store registered under the same ids since
   * then would lose its meters to a second removal.
   */
  synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    registry.remove(signInFailures);
    registry.remove(renewalFailures);
    registry.remove(tokenRemaining);
  }

  private double remainingSeconds() {
    final var lease = deadline;
    if (closed || lease == null) {
      return Double.NaN;
    }
    // the difference, not a comparison: System.nanoTime() may be any number, and may wrap
    return Math.max(0, lease.nanos() - nanoTime.getAsLong()) / NANOS_PER_SECOND;
  }

  private record Deadline(long nanos) {}
}
