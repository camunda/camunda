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

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class FixedStorageOrdinalRolloverStrategyTest {

  private static final long ROLLOVER_DELAY =
      FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY.toMillis();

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
  void shouldIssueStorageOrdinalsInTheConfiguredOrder() {
    // given a pool that is not sorted and has a repeated value that is not adjacent
    final var strategyWithUnsortedOrdinals =
        new FixedStorageOrdinalRolloverStrategy(List.of(33, 11, 22, 11), clock);

    // when
    final var first = strategyWithUnsortedOrdinals.getNextStorageOrdinal(null);
    final var afterFirst =
        strategyWithUnsortedOrdinals.getNextStorageOrdinal(record(33, 0L, "fixed", "global"));
    final var afterSecond =
        strategyWithUnsortedOrdinals.getNextStorageOrdinal(record(11, 0L, "fixed", "global"));
    final var afterLast =
        strategyWithUnsortedOrdinals.getNextStorageOrdinal(record(22, 0L, "fixed", "global"));

    // then
    assertThat(List.of(first, afterFirst, afterSecond, afterLast)).containsExactly(33, 11, 22, 33);
  }

  @Test
  void shouldRejectNullStorageOrdinals() {
    // when / then
    assertThatThrownBy(() -> new FixedStorageOrdinalRolloverStrategy(null, clock))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("storageOrdinals cannot be null");
  }

  @Test
  void shouldRejectStorageOrdinalsThatContainNull() {
    // given
    final List<Integer> storageOrdinals = Arrays.asList(11, null, 22);

    // when / then
    assertThatThrownBy(() -> new FixedStorageOrdinalRolloverStrategy(storageOrdinals, clock))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("storageOrdinals cannot contain null");
  }

  @Test
  void shouldRejectNullClock() {
    // given
    final var storageOrdinals = List.of(11);

    // when / then
    assertThatThrownBy(() -> new FixedStorageOrdinalRolloverStrategy(storageOrdinals, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("clock cannot be null");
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
    assertThat(strategy.isReservedAllocation()).isTrue();
  }

  @Test
  void shouldBeDueAFixedTimeAfterItBecameActive() {
    // when
    final var due = strategy.getNextRolloverDue(record(11, 1000L, "fixed", "global"));

    // then
    assertThat(due).isEqualTo(1000L + ROLLOVER_DELAY);
  }

  @Test
  void shouldTakeDueTimeFromTheActivationAndNotFromTheCreation() {
    // given a storage ordinal that the pool issued again, a long time after its creation
    final var issuedAgain = record(11, 1000L, "fixed", "global").setTransitionedAt(50_000L);
    now.set(50_000L + ROLLOVER_DELAY - 1);

    // when
    final var due = strategy.getNextRolloverDue(issuedAgain);
    final var shouldRollover = strategy.shouldRollover(issuedAgain);

    // then
    assertThat(due).isEqualTo(50_000L + ROLLOVER_DELAY);
    assertThat(shouldRollover).isFalse();
  }

  @Test
  void shouldNotRollOverBeforeDueTime() {
    // given
    final var ordinal = record(11, 1000L, "fixed", "global");
    now.set(1000L + ROLLOVER_DELAY - 1);

    // when
    final var shouldRollover = strategy.shouldRollover(ordinal);

    // then
    assertThat(shouldRollover).isFalse();
  }

  @Test
  void shouldRollOverAtDueTime() {
    // given
    final var ordinal = record(11, 1000L, "fixed", "global");
    now.set(1000L + ROLLOVER_DELAY);

    // when
    final var shouldRollover = strategy.shouldRollover(ordinal);

    // then
    assertThat(shouldRollover).isTrue();
  }

  @Test
  void shouldRollOverAfterDueTime() {
    // given
    final var ordinal = record(11, 1000L, "fixed", "global");
    now.set(1000L + ROLLOVER_DELAY + 1);

    // when
    final var shouldRollover = strategy.shouldRollover(ordinal);

    // then
    assertThat(shouldRollover).isTrue();
  }

  @Test
  void shouldNeverBeDueWhenThePoolHasOnlyTheActiveStorageOrdinal() {
    // given a pool of one storage ordinal, which is active for a long time
    final var strategyWithOneOrdinal = new FixedStorageOrdinalRolloverStrategy(List.of(11), clock);
    final var active = record(11, 0L, "fixed", "global");
    now.set(100 * ROLLOVER_DELAY);

    // when
    final var due = strategyWithOneOrdinal.getNextRolloverDue(active);
    final var shouldRollover = strategyWithOneOrdinal.shouldRollover(active);

    // then
    assertThat(due).isEqualTo(Long.MAX_VALUE);
    assertThat(shouldRollover).isFalse();
  }

  @Test
  void shouldNeverBeDueWhenThePoolHasOnlyOneDistinctStorageOrdinal() {
    // given a pool that repeats one storage ordinal, which is active for a long time
    final var strategyWithOneDistinctOrdinal =
        new FixedStorageOrdinalRolloverStrategy(List.of(11, 11), clock);
    final var active = record(11, 0L, "fixed", "global");
    now.set(100 * ROLLOVER_DELAY);

    // when
    final var due = strategyWithOneDistinctOrdinal.getNextRolloverDue(active);
    final var shouldRollover = strategyWithOneDistinctOrdinal.shouldRollover(active);

    // then
    assertThat(due).isEqualTo(Long.MAX_VALUE);
    assertThat(shouldRollover).isFalse();
  }

  @Test
  void shouldNeverBeDueWhenTheDueTimeDoesNotFitInALong() {
    // given a storage ordinal that became active so late that the delay goes past the largest long
    final var active = record(11, 0L, "fixed", "global").setTransitionedAt(Long.MAX_VALUE - 1);
    now.set(Long.MAX_VALUE - 1);

    // when
    final var due = strategy.getNextRolloverDue(active);
    final var shouldRollover = strategy.shouldRollover(active);

    // then
    assertThat(due).isEqualTo(StorageOrdinalRolloverStrategy.NEVER_DUE);
    assertThat(shouldRollover).isFalse();
  }

  @Test
  void shouldBeDueAtTheLargestLongWhenTheDueTimeStillFits() {
    // given
    final var active =
        record(11, 0L, "fixed", "global").setTransitionedAt(Long.MAX_VALUE - ROLLOVER_DELAY - 1);

    // when
    final var due = strategy.getNextRolloverDue(active);

    // then
    assertThat(due).isEqualTo(Long.MAX_VALUE - 1);
  }

  @Test
  void shouldRollOverToTheOnlyStorageOrdinalWhenAnotherOneIsActive() {
    // given a pool of one storage ordinal, and an active storage ordinal that is not in the pool
    final var strategyWithOneOrdinal = new FixedStorageOrdinalRolloverStrategy(List.of(11), clock);
    final var active = record(99, 1000L, "fixed", "global");
    now.set(1000L + ROLLOVER_DELAY);

    // when
    final var due = strategyWithOneOrdinal.getNextRolloverDue(active);
    final var shouldRollover = strategyWithOneOrdinal.shouldRollover(active);
    final var next = strategyWithOneOrdinal.getNextStorageOrdinal(active);

    // then
    assertThat(due).isEqualTo(1000L + ROLLOVER_DELAY);
    assertThat(shouldRollover).isTrue();
    assertThat(next).isEqualTo(11);
  }

  @Test
  void shouldApplyToReservedStorageOrdinalThatItIssued() {
    // when
    final var applies = strategy.shouldApply(record(11, 0L, "fixed", "global"));

    // then
    assertThat(applies).isTrue();
  }

  @Test
  void shouldNotApplyToReservedStorageOrdinalOfAnotherScope() {
    // when
    final var applies = strategy.shouldApply(record(11, 0L, "fixed", "partition:4"));

    // then
    assertThat(applies).isFalse();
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
    final var applies = strategy.shouldApply(record(500, 0L, "other", "partition:4"));

    // then
    assertThat(applies).isFalse();
  }

  /** A storage ordinal record that became active at its creation time. */
  private static StorageOrdinalManagementRecord record(
      final int storageOrdinal,
      final long createdAt,
      final String issuedByStrategy,
      final String issuedByStrategyScope) {
    return new StorageOrdinalManagementRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(createdAt)
        .setTransitionedAt(createdAt)
        .setIssuedByStrategy(issuedByStrategy)
        .setIssuedByStrategyScope(issuedByStrategyScope);
  }
}
