/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.FixedStorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

final class StorageOrdinalManagementBehavioursTest {

  private static final long NOW = 5000L;

  private final StorageOrdinalManagementState managementState =
      mock(StorageOrdinalManagementState.class);
  private final StorageOrdinalRolloverStrategy strategy =
      new FixedStorageOrdinalRolloverStrategy(List.of(11, 22), InstantSource.system());
  private final StorageOrdinalManagementBehaviours behaviours =
      new StorageOrdinalManagementBehaviours(
          managementState, List.of(strategy), InstantSource.fixed(Instant.ofEpochMilli(NOW)));

  @Test
  void shouldCreateActiveStorageOrdinalIssuedByStrategy() {
    // when
    final var record = behaviours.createStorageOrdinal(strategy, 11, 22);

    // then
    assertThat(record.getStorageOrdinal()).isEqualTo(11);
    assertThat(record.getCreatedAt()).isEqualTo(NOW);
    assertThat(record.getTransitionedAt()).isEqualTo(NOW);
    assertThat(record.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(record.getIssuedByStrategy()).isEqualTo(strategy.getShortCode());
    assertThat(record.getIssuedByStrategyScope()).isEqualTo(strategy.getScopeId());
    assertThat(record.getReplacedStorageOrdinal()).isEqualTo(22);
    assertThat(record.getClosedByStrategy()).isEmpty();
  }

  @Test
  void shouldMakeStorageOrdinalActiveAgainAndKeepItsCreationTime() {
    // given a closed storage ordinal that another strategy issued for another scope
    final var record =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setCreatedAt(500L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(1000L)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4")
            .setReplacedStorageOrdinal(5)
            .setClosedByStrategy("other");

    // when
    final var reactivated = behaviours.reactivateOrdinal(record, strategy, 33);

    // then
    assertThat(reactivated).isSameAs(record);
    assertThat(reactivated.getStorageOrdinal()).isEqualTo(11);
    assertThat(reactivated.getCreatedAt()).isEqualTo(500L);
    assertThat(reactivated.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(reactivated.getTransitionedAt()).isEqualTo(NOW);
    assertThat(reactivated.getIssuedByStrategy()).isEqualTo(strategy.getShortCode());
    assertThat(reactivated.getIssuedByStrategyScope()).isEqualTo(strategy.getScopeId());
    assertThat(reactivated.getReplacedStorageOrdinal()).isEqualTo(33);
    assertThat(reactivated.getClosedByStrategy()).isEmpty();
  }

  @Test
  void shouldCloseStorageOrdinalAtCurrentTime() {
    // given
    final var record =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setCreatedAt(500L)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setTransitionedAt(1000L)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");

    // when
    final var closed = behaviours.closeOrdinal(record, null);

    // then
    assertThat(closed).isSameAs(record);
    assertThat(closed.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getTransitionedAt()).isEqualTo(NOW);
    assertThat(closed.getClosedByStrategy()).isEmpty();
    assertThat(closed.getStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getCreatedAt()).isEqualTo(500L);
    assertThat(closed.getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(closed.getIssuedByStrategyScope()).isEqualTo("global");
  }

  @Test
  void shouldClearClosedByStrategyOfAnEarlierCloseWhenNoStrategyClosesIt() {
    // given a storage ordinal that a strategy closed before, and that was issued again
    final var record =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setClosedByStrategy("fixed");

    // when
    final var closed = behaviours.closeOrdinal(record, null);

    // then
    assertThat(closed.getClosedByStrategy()).isEmpty();
  }

  @Test
  void shouldSetStrategyThatClosesTheStorageOrdinal() {
    // given
    final var record =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setClosedByStrategy("other");

    // when
    final var closed = behaviours.closeOrdinal(record, "fixed");

    // then
    assertThat(closed.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getTransitionedAt()).isEqualTo(NOW);
    assertThat(closed.getClosedByStrategy()).isEqualTo("fixed");
  }

  @Test
  void shouldWrapPersistedStorageOrdinalIntoRecord() {
    // given
    final var persisted =
        new PersistedStorageOrdinal()
            .setStorageOrdinal(7)
            .setCreatedAt(1000L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setStatusTransitionedAt(2000L)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(6)
            .setClosedByStrategy("manual");

    // when
    final var record = behaviours.wrap(persisted);

    // then
    assertThat(record.getStorageOrdinal()).isEqualTo(7);
    assertThat(record.getCreatedAt()).isEqualTo(1000L);
    assertThat(record.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(record.getTransitionedAt()).isEqualTo(2000L);
    assertThat(record.getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(record.getIssuedByStrategyScope()).isEqualTo("global");
    assertThat(record.getReplacedStorageOrdinal()).isEqualTo(6);
    assertThat(record.getClosedByStrategy()).isEqualTo("manual");
  }

  @Test
  void shouldReturnActiveStorageOrdinalOfScopeFromState() {
    // given
    when(managementState.maybeActiveStorageOrdinalByStrategyScope("global"))
        .thenReturn(OptionalInt.of(11));
    when(managementState.maybeActiveStorageOrdinalByStrategyScope("4"))
        .thenReturn(OptionalInt.empty());

    // when
    final var global = behaviours.maybeActiveStorageOrdinalByStrategyScope("global");
    final var partition = behaviours.maybeActiveStorageOrdinalByStrategyScope("4");

    // then
    assertThat(global).hasValue(11);
    assertThat(partition).isEmpty();
  }

  @Test
  void shouldReturnStoredStorageOrdinalFromState() {
    // given
    final var stored = new PersistedStorageOrdinal().setStorageOrdinal(11);
    when(managementState.getStorageOrdinal(11)).thenReturn(Optional.of(stored));
    when(managementState.getStorageOrdinal(22)).thenReturn(Optional.empty());

    // when
    final var found = behaviours.maybeGetStorageOrdinalRecord(11);
    final var missing = behaviours.maybeGetStorageOrdinalRecord(22);

    // then
    assertThat(found).containsSame(stored);
    assertThat(missing).isEmpty();
  }

  @Test
  void shouldReturnConfiguredStrategies() {
    // when
    final var strategies = behaviours.getRolloverStrategies();

    // then
    assertThat(strategies).containsExactly(strategy);
  }

  @Test
  void shouldReturnActiveOrdinalsFromState() {
    // given
    final var active = new PersistedStorageOrdinal().setStorageOrdinal(11);
    when(managementState.getActiveStorageOrdinals()).thenReturn(List.of(active));

    // when
    final var activeOrdinals = behaviours.getActiveOrdinals();

    // then
    assertThat(activeOrdinals).containsExactly(active);
  }

  @Test
  void shouldFindStrategyThatAppliesToStorageOrdinal() {
    // given
    final var ordinal =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global");

    // when
    final var found = behaviours.maybeGetRolloverUsingStrategy(ordinal);

    // then
    assertThat(found).containsSame(strategy);
  }

  @Test
  void shouldFindNoStrategyWhenNoneApplies() {
    // given
    final var ordinal =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(2000)
            .setIssuedByStrategy("other")
            .setIssuedByStrategyScope("4");

    // when
    final var found = behaviours.maybeGetRolloverUsingStrategy(ordinal);

    // then
    assertThat(found).isEmpty();
  }

  @Test
  void shouldPreferStrategyWithLowestPriorityValue() {
    // given
    final var globalStrategy =
        applicableStrategy(StorageOrdinalRolloverStrategy.GLOBAL_SCOPE_PRIORITY);
    final var partitionStrategy =
        applicableStrategy(StorageOrdinalRolloverStrategy.PARTITION_SCOPE_PRIORITY);
    final var ordinal = new StorageOrdinalManagementRecord().setStorageOrdinal(11);

    // when
    final var globalFirst =
        new StorageOrdinalManagementBehaviours(
                managementState, List.of(globalStrategy, partitionStrategy), InstantSource.system())
            .maybeGetRolloverUsingStrategy(ordinal);
    final var partitionFirst =
        new StorageOrdinalManagementBehaviours(
                managementState, List.of(partitionStrategy, globalStrategy), InstantSource.system())
            .maybeGetRolloverUsingStrategy(ordinal);

    // then
    assertThat(globalFirst).containsSame(partitionStrategy);
    assertThat(partitionFirst).containsSame(partitionStrategy);
  }

  private static StorageOrdinalRolloverStrategy applicableStrategy(final int priority) {
    final var applicable = mock(StorageOrdinalRolloverStrategy.class);
    when(applicable.shouldApply(any())).thenReturn(true);
    when(applicable.getPriority()).thenReturn(priority);
    return applicable;
  }
}
