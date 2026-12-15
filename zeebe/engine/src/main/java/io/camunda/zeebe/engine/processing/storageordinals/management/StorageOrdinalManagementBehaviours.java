/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management;

import io.camunda.zeebe.engine.processing.storageordinals.management.rollover.StorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import java.time.InstantSource;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/** Shared helpers for the storage ordinal processors and schedulers. */
public final class StorageOrdinalManagementBehaviours {

  private final List<StorageOrdinalRolloverStrategy> rolloverStrategies;

  private final InstantSource clock;
  private final StorageOrdinalManagementState managementState;

  public StorageOrdinalManagementBehaviours(
      final StorageOrdinalManagementState managementState,
      final List<StorageOrdinalRolloverStrategy> rolloverStrategies,
      final InstantSource clock) {
    this.managementState = managementState;
    this.rolloverStrategies = rolloverStrategies;
    this.clock = clock;
  }

  /** Returns the rollover strategies that are enabled. */
  public List<StorageOrdinalRolloverStrategy> getRolloverStrategies() {
    return rolloverStrategies;
  }

  /** Copies a persisted storage ordinal into a new storage ordinal record. */
  public StorageOrdinalRecord wrap(final PersistedStorageOrdinal persisted) {
    return new StorageOrdinalRecord()
        .setStorageOrdinal(persisted.getStorageOrdinal())
        .setCreatedAt(persisted.getCreatedAt())
        .setStatus(persisted.getStatus())
        .setTransitionedAt(persisted.getStatusTransitionedAt())
        .setIssuedByStrategy(persisted.getIssuedByStrategy())
        .setIssuedByStrategyScope(persisted.getIssuedByStrategyScope())
        .setReplacedStorageOrdinal(persisted.getReplacedStorageOrdinal())
        .setClosedByStrategy(persisted.getClosedByStrategy());
  }

  /**
   * Creates an active storage ordinal record that the given strategy issues. The creation time and
   * the transition time are the current time.
   *
   * @param replacesOrdinal the storage ordinal that the new one replaces as the active storage
   *     ordinal of the scope, or {@code -1} if the scope has none
   */
  public StorageOrdinalRecord createStorageOrdinal(
      final StorageOrdinalRolloverStrategy strategy, final int ordinal, final int replacesOrdinal) {
    final long now = clock.millis();
    return new StorageOrdinalRecord()
        .setStorageOrdinal(ordinal)
        .setCreatedAt(now)
        .setIssuedByStrategy(strategy.getShortCode())
        .setIssuedByStrategyScope(strategy.getScopeId())
        .setReplacedStorageOrdinal(replacesOrdinal)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(now);
  }

  /** Returns the active storage ordinals from the state, one for each scope. */
  public List<PersistedStorageOrdinal> getActiveOrdinals() {
    return managementState.getActiveStorageOrdinals();
  }

  /** Returns the storage ordinal that is active for the scope id, or empty if there is none. */
  public OptionalInt maybeActiveStorageOrdinalByStrategyScope(final String strategyScope) {
    return managementState.maybeActiveStorageOrdinalByStrategyScope(strategyScope);
  }

  /**
   * Makes the given storage ordinal record active again for the given strategy and returns the same
   * record. This is for a storage ordinal that is in the state already, for example one that a
   * fixed pool issues again. The record keeps its creation time, the transition time is the current
   * time, and the strategy of an earlier close is cleared.
   *
   * @param replacesOrdinal the storage ordinal that this one replaces as the active storage ordinal
   *     of the scope, or {@code -1} if the scope has none
   */
  public StorageOrdinalRecord reactivateOrdinal(
      final StorageOrdinalRecord storageOrdinalRecord,
      final StorageOrdinalRolloverStrategy strategy,
      final int replacesOrdinal) {
    return storageOrdinalRecord
        .setIssuedByStrategy(strategy.getShortCode())
        .setIssuedByStrategyScope(strategy.getScopeId())
        .setReplacedStorageOrdinal(replacesOrdinal)
        .setClosedByStrategy("")
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(clock.millis());
  }

  /**
   * Marks the given storage ordinal record as closed at the current time and returns the same
   * record.
   *
   * @param closedByStrategy the short code of the strategy that made the decision to close, or
   *     {@code null} if no strategy made it. With {@code null}, the strategy of an earlier close is
   *     cleared
   */
  public StorageOrdinalRecord closeOrdinal(
      final StorageOrdinalRecord storageOrdinalRecord, final String closedByStrategy) {
    return storageOrdinalRecord
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setTransitionedAt(clock.millis())
        .setClosedByStrategy(Optional.ofNullable(closedByStrategy).orElse(""));
  }

  /**
   * Returns the strategy that manages the given active storage ordinal. When more than one strategy
   * applies, the one with the lowest priority value wins. The result is empty when no strategy
   * applies.
   */
  public Optional<StorageOrdinalRolloverStrategy> maybeGetRolloverUsingStrategy(
      final StorageOrdinalRecord ordinalRecord) {
    return rolloverStrategies.stream()
        .filter(strategy -> strategy.shouldApply(ordinalRecord))
        .min(Comparator.comparingInt(StorageOrdinalRolloverStrategy::getPriority));
  }

  /** Returns a copy of the stored storage ordinal, or empty if it is not in the state. */
  public Optional<PersistedStorageOrdinal> maybeGetStorageOrdinalRecord(final int storageOrdinal) {
    return managementState.getStorageOrdinal(storageOrdinal);
  }

  public List<PersistedStorageOrdinal> getOrdinalRecords(final List<Integer> ordinals) {
    // TODO: @yohanfernando >> TBD
    return List.of();
  }
}
