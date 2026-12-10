/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals;

import io.camunda.zeebe.engine.processing.storageordinals.rollover.StorageOrdinalRolloverStrategy;
import io.camunda.zeebe.engine.state.storageordinal.PersistedStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;

/** Shared helpers for the storage ordinal processors and schedulers. */
public final class StorageOrdinalManagementBehaviours {

  private final List<StorageOrdinalRolloverStrategy> rolloverStrategies;

  private final InstantSource clock;

  public StorageOrdinalManagementBehaviours(
      final List<StorageOrdinalRolloverStrategy> rolloverStrategies, final InstantSource clock) {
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

  public List<Integer> getActiveOrdinals() {
    // TODO: @yohanfernando >> TBD
    return List.of();
  }

  public List<PersistedStorageOrdinal> getOrdinalRecords(final List<Integer> ordinals) {
    // TODO: @yohanfernando >> TBD
    return List.of();
  }

  public Optional<StorageOrdinalRolloverStrategy> maybeGetShouldRolloverUsingStrategy(
      final PersistedStorageOrdinal ordinal) {
    // TODO: @yohanfernando >> TBD
    return Optional.empty();
  }
}
