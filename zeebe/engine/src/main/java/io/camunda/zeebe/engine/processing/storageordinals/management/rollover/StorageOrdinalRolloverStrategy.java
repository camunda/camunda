/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.protocol.record.value.StorageOrdinalManagementRecordValue;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Decides which storage ordinal to issue next and when to check for the next rollover. Each
 * strategy serves one scope and one scope id.
 */
@NullMarked
public interface StorageOrdinalRolloverStrategy {

  /**
   * The due time of a storage ordinal that is never due for a rollover. A strategy must return this
   * value, and not 0 or a negative value, when it has no due time. The scheduler runs again at the
   * earliest due time of all strategies, and a due time in the past makes it run again at once.
   */
  long NEVER_DUE = Long.MAX_VALUE;

  /**
   * Returns the short stable code that identifies the strategy. It is stored on each storage
   * ordinal that the strategy issues.
   */
  String getShortCode();

  /** Returns the kind of target that the strategy serves, for example {@code global}. */
  String getScope();

  /**
   * Returns the identifier of the target inside the scope, for example {@code global}, {@code
   * partition:<partitionId>}, {@code key:<processDefinitionKey>} or {@code
   * processId:<bpmnProcessId>}.
   */
  String getScopeId();

  /**
   * Returns true when the strategy issues storage ordinals from the reserved range, from 1 to 1000.
   */
  boolean isReservedAllocation();

  /** Returns true when this strategy manages the given active storage ordinal. */
  boolean shouldApply(StorageOrdinalManagementRecordValue ordinal);

  /** Returns true when the given active storage ordinal must be replaced now. */
  boolean shouldRollover(StorageOrdinalManagementRecordValue ordinal);

  /**
   * Returns the storage ordinal to issue next. It comes after {@code current} in the order of the
   * strategy.
   *
   * @param current the active storage ordinal that is replaced, or {@code null} when the scope has
   *     no active storage ordinal
   */
  int getNextStorageOrdinal(@Nullable StorageOrdinalManagementRecordValue current);

  /**
   * Returns the time at which the given storage ordinal is due for a rollover, in epoch
   * milliseconds. The scheduler does not need to check the storage ordinal before this time.
   *
   * @param ordinal the storage ordinal to check
   * @return the due time in epoch milliseconds, or {@link #NEVER_DUE} when the storage ordinal is
   *     never due, for example because the strategy does not use time
   */
  long getNextRolloverDue(StorageOrdinalManagementRecordValue ordinal);
}
