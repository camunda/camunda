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
        .setClosedByStrategy(persisted.getClosedByStrategy());
  }

  /**
   * Creates an active storage ordinal record that the given strategy issues. The creation time and
   * the transition time are the current time.
   */
  public StorageOrdinalRecord createStorageOrdinal(
      final StorageOrdinalRolloverStrategy strategy, final Integer ordinal) {
    final long now = clock.millis();
    return new StorageOrdinalRecord()
        .setStorageOrdinal(ordinal)
        .setCreatedAt(now)
        .setIssuedByStrategy(strategy.getShortCode())
        .setIssuedByStrategyScope(strategy.getScopeId())
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(now);
  }

  /** Returns {@code true} if the state holds a storage ordinal in any status. */
  public boolean hasManagementStorageOrdinal() {
    return managementState.hasManagementStorageOrdinal();
  }

  /** Returns the active storage ordinals from the state, one for each scope. */
  public List<PersistedStorageOrdinal> getActiveOrdinals() {
    return managementState.getActiveStorageOrdinals();
  }

  /**
   * Marks the given storage ordinal record as closed at the current time and returns the same
   * record. It clears the strategy of an earlier close, because no strategy made this decision.
   */
  public StorageOrdinalRecord closeOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    return storageOrdinalRecord
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setTransitionedAt(clock.millis())
        .setClosedByStrategy("");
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

  public List<PersistedStorageOrdinal> getOrdinalRecords(final List<Integer> ordinals) {
    // TODO: @yohanfernando >> TBD
    return List.of();
  }
}
