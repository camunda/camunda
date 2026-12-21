/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.immutable.StorageOrdinalState;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalLifecycleRelated;

/**
 * Write access to the storage ordinals of one view and to the storage ordinal that is active for a
 * scope in that view.
 *
 * @param <R> the type of the record that holds the storage ordinal and its lifecycle data
 * @param <P> the type that the state uses to store one storage ordinal
 */
public interface MutableStorageOrdinalState<R extends StorageOrdinalLifecycleRelated, P>
    extends StorageOrdinalState<P> {

  /**
   * Stores the storage ordinal. An entry that already has the same storage ordinal is replaced.
   *
   * @param storageOrdinalRecord the record that holds the storage ordinal and its lifecycle data
   */
  void createStorageOrdinal(R storageOrdinalRecord);

  /**
   * Makes the storage ordinal the active one for the scope id of the record. The earlier active
   * storage ordinal of that scope is replaced.
   *
   * @param storageOrdinalRecord the record whose {@code getIssuedByStrategyScope()} names the scope
   */
  void setActiveStorageOrdinal(R storageOrdinalRecord);

  /**
   * Stores the storage ordinal of the record with the status {@code CLOSED}. The stored entry is
   * replaced.
   *
   * @param storageOrdinalRecord the record that holds the storage ordinal to close
   */
  void closeStorageOrdinal(R storageOrdinalRecord);

  /**
   * Removes the active pointer of the scope id of the record, if it points to the storage ordinal
   * of the record. If the pointer of that scope is at another storage ordinal, it stays. The
   * pointers of other scopes are not read.
   *
   * @param storageOrdinalRecord the record that holds the storage ordinal to deactivate, and whose
   *     {@code getIssuedByStrategyScope()} names the scope
   */
  void removeActiveStorageOrdinal(R storageOrdinalRecord);
}
