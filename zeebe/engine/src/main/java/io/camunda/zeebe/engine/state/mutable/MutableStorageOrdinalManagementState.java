/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;

/** Write access to the storage ordinals and to the storage ordinal that is active for a scope. */
public interface MutableStorageOrdinalManagementState extends StorageOrdinalManagementState {

  /**
   * Stores the storage ordinal. An entry that already has the same storage ordinal is replaced.
   *
   * @param storageOrdinalRecord the record that holds the storage ordinal and its lifecycle data
   */
  void createStorageOrdinal(StorageOrdinalManagementRecord storageOrdinalRecord);

  /**
   * Makes the storage ordinal the active one for the scope id of the record. The earlier active
   * storage ordinal of that scope is replaced.
   *
   * @param storageOrdinalRecord the record whose {@code getIssuedByStrategyScope()} names the scope
   */
  void setActiveStorageOrdinal(StorageOrdinalManagementRecord storageOrdinalRecord);

  /**
   * Stores the storage ordinal of the record with the status {@code CLOSED}. The stored entry is
   * replaced.
   *
   * @param storageOrdinalRecord the record that holds the storage ordinal to close
   */
  void closeStorageOrdinal(StorageOrdinalManagementRecord storageOrdinalRecord);

  /**
   * Removes the active pointer of the scope id of the record, if it points to the storage ordinal
   * of the record. If the pointer of that scope is at another storage ordinal, it stays. The
   * pointers of other scopes are not read.
   *
   * @param storageOrdinalRecord the record that holds the storage ordinal to deactivate, and whose
   *     {@code getIssuedByStrategyScope()} names the scope
   */
  void removeActiveStorageOrdinal(StorageOrdinalManagementRecord storageOrdinalRecord);
}
