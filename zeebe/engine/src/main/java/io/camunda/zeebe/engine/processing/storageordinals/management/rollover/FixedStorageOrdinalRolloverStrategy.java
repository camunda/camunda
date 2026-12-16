/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;

/**
 * Issues the configured storage ordinals in order. It finds the next one from the active storage
 * ordinal, so the position survives a restart. After the last one, it starts again from the first
 * one. A storage ordinal is due for a rollover a fixed time after it became active. If the pool has
 * only one storage ordinal, and it is the active one, it is never due.
 */
public final class FixedStorageOrdinalRolloverStrategy implements StorageOrdinalRolloverStrategy {

  static final Duration DEFAULT_ROLLOVER_DELAY = Duration.ofHours(1);

  private final List<Integer> storageOrdinals;
  private final InstantSource clock;
  private final Duration rolloverDelay;

  public FixedStorageOrdinalRolloverStrategy(
      final List<Integer> storageOrdinals, final InstantSource clock) {
    if (storageOrdinals.isEmpty()) {
      throw new IllegalArgumentException("No storage ordinals specified");
    }
    // a repeated ordinal would make the lookup of the next one stop at its first position
    this.storageOrdinals = storageOrdinals.stream().distinct().toList();
    this.clock = clock;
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
  public int getPriority() {
    return GLOBAL_SCOPE_PRIORITY;
  }

  @Override
  public boolean isReservedAllocation() {
    return true;
  }

  @Override
  public boolean shouldApply(final StorageOrdinalManagementRecord ordinal) {
    if (ordinal.getIssuedByStrategy().equals(getShortCode())) {
      // this strategy issued the ordinal
      return true;
    }

    // another strategy issued the ordinal, but it is in the same scope and in the reserved range
    return ordinal.getIssuedByStrategyScope().equals(getScopeId())
        && isReservedAllocation()
            == StorageOrdinalUtils.isReservedOrdinal(ordinal.getStorageOrdinal());
  }

  @Override
  public boolean shouldRollover(final StorageOrdinalManagementRecord ordinal) {
    return getNextRolloverDue(ordinal) <= clock.millis();
  }

  @Override
  public int getNextStorageOrdinal(final StorageOrdinalManagementRecord storageOrdinal) {
    int idx = 0;
    if (storageOrdinal != null) {
      idx = storageOrdinals.indexOf(storageOrdinal.getStorageOrdinal()) + 1;
      idx = idx >= storageOrdinals.size() ? 0 : idx;
    }
    return storageOrdinals.get(idx);
  }

  @Override
  public long getNextRolloverDue(final StorageOrdinalManagementRecord ordinal) {
    if (getNextStorageOrdinal(ordinal) == ordinal.getStorageOrdinal()) {
      // the pool has only this storage ordinal, so there is no other one to roll over to. The due
      // time must say so too, a due time in the past makes the scheduler run again at once
      return Long.MAX_VALUE;
    }
    // from the time it became active and not from its creation time, because a storage ordinal that
    // the pool issues again keeps the creation time of its first use
    return ordinal.getTransitionedAt() + rolloverDelay.toMillis();
  }
}
