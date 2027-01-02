/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.partition;

import io.camunda.zeebe.engine.state.immutable.StorageOrdinalPartitionState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedPartitionStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import java.util.Optional;
import java.util.OptionalInt;

/** Shared helpers for the storage ordinal partition processors. */
public final class StorageOrdinalPartitionBehaviours {

  private final StorageOrdinalPartitionState partitionState;
  private final int partitionId;

  public StorageOrdinalPartitionBehaviours(
      final StorageOrdinalPartitionState partitionState, final int partitionId) {
    this.partitionState = partitionState;
    this.partitionId = partitionId;
  }

  /** Returns the storage ordinal that is active for the scope id, or empty if there is none. */
  public OptionalInt maybeActiveStorageOrdinalByStrategyScope(final String strategyScope) {
    return partitionState.maybeActiveStorageOrdinalByStrategyScope(strategyScope);
  }

  /** Returns a copy of the stored storage ordinal, or empty if it is not in the state. */
  public Optional<PersistedPartitionStorageOrdinal> maybeGetStorageOrdinalRecord(
      final int storageOrdinal) {
    return partitionState.getStorageOrdinal(storageOrdinal);
  }

  /**
   * Returns the record of the activation that a command asks for, as a new record. The record is
   * active and has the id of this partition, all other values are those of the command.
   */
  public StorageOrdinalPartitionRecord activateOrdinal(
      final StorageOrdinalPartitionRecord activateRecord) {
    return activateRecord.copy().setStatus(StorageOrdinalStatus.ACTIVE).setPartitionId(partitionId);
  }

  /**
   * Returns the closed record of a stored storage ordinal, as a new record. The record takes the
   * storage ordinal and its scope from the state, so that a command cannot change the stored
   * values, and it has the id of this partition.
   *
   * @param transitionedAt the time of the close
   */
  public StorageOrdinalPartitionRecord closeOrdinal(
      final PersistedPartitionStorageOrdinal storedOrdinal, final long transitionedAt) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storedOrdinal.getStorageOrdinal())
        .setIssuedByStrategyScope(storedOrdinal.getIssuedByStrategyScope())
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setTransitionedAt(transitionedAt)
        .setPartitionId(partitionId);
  }
}
