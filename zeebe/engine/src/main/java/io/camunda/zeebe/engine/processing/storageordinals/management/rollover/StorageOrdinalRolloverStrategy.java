/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;

/**
 * Decides which storage ordinal to issue next and when to check for the next rollover. Each
 * strategy serves one scope and one scope id.
 */
public interface StorageOrdinalRolloverStrategy {

  /** Priority of a strategy that serves the global scope. */
  int GLOBAL_SCOPE_PRIORITY = 100;

  /** Priority of a strategy that serves one partition. It wins over a global strategy. */
  int PARTITION_SCOPE_PRIORITY = 50;

  /**
   * Returns the short stable code that identifies the strategy. It is stored on each storage
   * ordinal that the strategy issues.
   */
  String getShortCode();

  /** Returns the kind of target that the strategy serves, for example {@code global}. */
  String getScope();

  /**
   * Returns the identifier of the target inside the scope, for example {@code global}, or {@code 4}
   * for partition 4.
   */
  String getScopeId();

  /**
   * Returns the priority of the strategy. When more than one strategy applies to a storage ordinal,
   * the strategy with the lowest value wins. A narrower scope has a lower value.
   */
  int getPriority();

  /**
   * Returns true when the strategy issues storage ordinals from the reserved range, from 1 to 1000.
   */
  boolean isReservedAllocation();

  /** Returns true when this strategy manages the given active storage ordinal. */
  boolean shouldApply(StorageOrdinalManagementRecord ordinal);

  /** Returns true when the given active storage ordinal must be replaced now. */
  boolean shouldRollover(StorageOrdinalManagementRecord ordinal);

  /**
   * Returns the storage ordinal to issue next. It comes after {@code current} in the order of the
   * strategy.
   *
   * @param current the active storage ordinal that is replaced, or {@code null} when the scope has
   *     no active storage ordinal
   */
  int getNextStorageOrdinal(StorageOrdinalManagementRecord current);

  /**
   * Returns the time at which the given storage ordinal is due for a rollover, in epoch
   * milliseconds. The scheduler does not need to check the storage ordinal before this time.
   *
   * @param ordinal the storage ordinal to check
   */
  long getNextRolloverDue(StorageOrdinalManagementRecord ordinal);
}
