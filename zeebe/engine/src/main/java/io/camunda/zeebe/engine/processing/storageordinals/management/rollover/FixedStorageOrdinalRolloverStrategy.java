/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalManagementRecordValue;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Issues the configured storage ordinals in the configured order. A storage ordinal that is
 * configured more than once counts only once. It finds the next one from the active storage
 * ordinal, so the position survives a restart. After the last one, it starts again from the first
 * one. A storage ordinal is due for a rollover a fixed time after it became active. If the pool has
 * only one storage ordinal, and it is the active one, it is never due.
 */
@NullMarked
public final class FixedStorageOrdinalRolloverStrategy implements StorageOrdinalRolloverStrategy {

  static final Duration DEFAULT_ROLLOVER_DELAY = Duration.ofMillis(10_000);

  private final List<Integer> storageOrdinals;
  private final InstantSource clock;
  private final Duration rolloverDelay;

  public FixedStorageOrdinalRolloverStrategy(
      final List<Integer> storageOrdinals, final InstantSource clock) {
    requireNonNull(storageOrdinals, "storageOrdinals cannot be null");
    if (storageOrdinals.isEmpty()) {
      throw new IllegalArgumentException("No storage ordinals specified");
    }
    storageOrdinals.forEach(
        storageOrdinal -> requireNonNull(storageOrdinal, "storageOrdinals cannot contain null"));
    // each storage ordinal must be in the pool only once, because the next one is found from the
    // position of the active one. distinct() keeps the first occurrence and the configured order
    this.storageOrdinals = storageOrdinals.stream().distinct().toList();
    this.clock = requireNonNull(clock, "clock cannot be null");
    rolloverDelay = DEFAULT_ROLLOVER_DELAY;
  }

  @Override
  public String getShortCode() {
    return "fixed";
  }

  @Override
  public String getScope() {
    return "global";
  }

  @Override
  public String getScopeId() {
    return "global";
  }

  @Override
  public boolean isReservedAllocation() {
    return true;
  }

  @Override
  public boolean shouldApply(final StorageOrdinalManagementRecordValue ordinal) {
    if (!ordinal.getIssuedByStrategyScope().equals(getScopeId())) {
      // the storage ordinal belongs to another scope, also when a fixed strategy issued it
      return false;
    }

    if (ordinal.getIssuedByStrategy().equals(getShortCode())) {
      // this strategy issued the storage ordinal
      return true;
    }

    // another strategy issued the storage ordinal, but it is in the reserved range of this scope
    return isReservedAllocation()
        == StorageOrdinalUtils.isReservedOrdinal(ordinal.getStorageOrdinal());
  }

  @Override
  public boolean shouldRollover(final StorageOrdinalManagementRecordValue ordinal) {
    return getNextRolloverDue(ordinal) <= clock.millis();
  }

  @Override
  public int getNextStorageOrdinal(
      final @Nullable StorageOrdinalManagementRecordValue storageOrdinal) {
    int idx = 0;
    if (storageOrdinal != null) {
      idx = storageOrdinals.indexOf(storageOrdinal.getStorageOrdinal()) + 1;
      idx = idx >= storageOrdinals.size() ? 0 : idx;
    }
    return storageOrdinals.get(idx);
  }

  @Override
  public long getNextRolloverDue(final StorageOrdinalManagementRecordValue ordinal) {
    if (getNextStorageOrdinal(ordinal) == ordinal.getStorageOrdinal()) {
      // the pool has only this storage ordinal, so there is no other one to roll over to
      return StorageOrdinalRolloverStrategy.NEVER_DUE;
    }
    // the delay starts at the time the storage ordinal became active, not at its creation time. A
    // storage ordinal that the pool issues again keeps the creation time of its first use
    final long transitionedAt = ordinal.getTransitionedAt();
    final long rolloverDelayMillis = rolloverDelay.toMillis();
    if (transitionedAt > Long.MAX_VALUE - rolloverDelayMillis) {
      // the due time does not fit in a long. The sum would wrap to a negative time, which is in
      // the past and makes the scheduler roll over at once
      return StorageOrdinalRolloverStrategy.NEVER_DUE;
    }
    return transitionedAt + rolloverDelayMillis;
  }
}
