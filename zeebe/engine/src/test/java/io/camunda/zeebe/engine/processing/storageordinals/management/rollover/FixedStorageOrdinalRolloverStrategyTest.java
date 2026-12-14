/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class FixedStorageOrdinalRolloverStrategyTest {

  private final AtomicLong now = new AtomicLong();
  private final InstantSource clock = () -> Instant.ofEpochMilli(now.get());
  private final FixedStorageOrdinalRolloverStrategy strategy =
      new FixedStorageOrdinalRolloverStrategy(List.of(11, 22, 33), clock);

  @Test
  void shouldIssueFirstStorageOrdinalWhenThereIsNoCurrentOne() {
    // when
    final var next = strategy.getNextStorageOrdinal(null);

    // then
    assertThat(next).isEqualTo(11);
  }

  @Test
  void shouldIssueStorageOrdinalAfterTheCurrentOne() {
    // when
    final var next = strategy.getNextStorageOrdinal(record(11, 0L, "fixed", "global"));

    // then
    assertThat(next).isEqualTo(22);
  }

  @Test
  void shouldStartAgainAfterTheLastOrdinal() {
    // when
    final var next = strategy.getNextStorageOrdinal(record(33, 0L, "fixed", "global"));

    // then
    assertThat(next).isEqualTo(11);
  }

  @Test
  void shouldIssueFirstStorageOrdinalWhenCurrentOneIsNotConfigured() {
    // when
    final var next = strategy.getNextStorageOrdinal(record(99, 0L, "fixed", "global"));

    // then
    assertThat(next).isEqualTo(11);
  }

  @Test
  void shouldIgnoreRepeatedStorageOrdinals() {
    // given
    final var strategyWithRepeatedOrdinal =
        new FixedStorageOrdinalRolloverStrategy(List.of(11, 11, 22), clock);

    // when
    final var next =
        strategyWithRepeatedOrdinal.getNextStorageOrdinal(record(11, 0L, "fixed", "global"));

    // then
    assertThat(next).isEqualTo(22);
  }

  @Test
  void shouldRejectEmptyStorageOrdinals() {
    // given
    final List<Integer> storageOrdinals = List.of();

    // when / then
    assertThatThrownBy(() -> new FixedStorageOrdinalRolloverStrategy(storageOrdinals, clock))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("No storage ordinals specified");
  }

  @Test
  void shouldIdentifyAsFixedGlobalStrategy() {
    // when / then
    assertThat(strategy.getShortCode()).isEqualTo("fixed");
    assertThat(strategy.getScope()).isEqualTo("global");
    assertThat(strategy.getScopeId()).isEqualTo("global");
    assertThat(strategy.getPriority())
        .isEqualTo(StorageOrdinalRolloverStrategy.GLOBAL_SCOPE_PRIORITY);
    assertThat(strategy.isReservedAllocation()).isTrue();
  }

  @Test
  void shouldReturnRemainingRolloverDelay() {
    // given
    now.set(4000L);

    // when
    final var delay = strategy.getNextRolloverDelay(record(11, 1000L, "fixed", "global"));

    // then
    assertThat(delay).isEqualTo(Duration.ofSeconds(7));
  }

  @Test
  void shouldReturnZeroRolloverDelayWhenOrdinalIsDue() {
    // given
    now.set(100_000L);

    // when
    final var delay = strategy.getNextRolloverDelay(record(11, 1000L, "fixed", "global"));

    // then
    assertThat(delay).isEqualTo(Duration.ZERO);
  }

  @Test
  void shouldNotRollOverBeforeDelayPassed() {
    // given
    now.set(FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY.toMillis() - 1);

    // when
    final var shouldRollover = strategy.shouldRollover(record(11, 0L, "fixed", "global"));

    // then
    assertThat(shouldRollover).isFalse();
  }

  @Test
  void shouldRollOverWhenDelayPassed() {
    // given
    now.set(FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY.toMillis());

    // when
    final var shouldRollover = strategy.shouldRollover(record(11, 0L, "fixed", "global"));

    // then
    assertThat(shouldRollover).isTrue();
  }

  @Test
  void shouldApplyToStorageOrdinalIssuedByFixedStrategy() {
    // when
    final var applies = strategy.shouldApply(record(2000, 0L, "fixed", "4"));

    // then
    assertThat(applies).isTrue();
  }

  @Test
  void shouldApplyToReservedStorageOrdinalOfTheSameScope() {
    // when
    final var applies = strategy.shouldApply(record(500, 0L, "other", "global"));

    // then
    assertThat(applies).isTrue();
  }

  @Test
  void shouldNotApplyToNonReservedStorageOrdinalOfTheSameScope() {
    // when
    final var applies = strategy.shouldApply(record(2000, 0L, "other", "global"));

    // then
    assertThat(applies).isFalse();
  }

  @Test
  void shouldNotApplyToStorageOrdinalOfAnotherScope() {
    // when
    final var applies = strategy.shouldApply(record(500, 0L, "other", "4"));

    // then
    assertThat(applies).isFalse();
  }

  private static StorageOrdinalRecord record(
      final int storageOrdinal,
      final long createdAt,
      final String issuedByStrategy,
      final String issuedByStrategyScope) {
    return new StorageOrdinalRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(createdAt)
        .setIssuedByStrategy(issuedByStrategy)
        .setIssuedByStrategyScope(issuedByStrategyScope);
  }
}
