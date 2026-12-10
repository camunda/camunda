/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.rollover;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import java.time.Duration;
import java.util.List;

/**
 * Issues the configured storage ordinals in order. After the last one, it starts again from the
 * first one.
 */
public final class FixedStorageOrdinalRolloverStrategy implements StorageOrdinalRolloverStrategy {

  private final List<Integer> storageOrdinals;
  // this is not threadsafe, but this should only get called on the actor thread
  private int next = 0;

  public FixedStorageOrdinalRolloverStrategy(final List<Integer> storageOrdinals) {
    if (storageOrdinals.isEmpty()) {
      throw new IllegalArgumentException("No storage ordinals specified");
    }
    this.storageOrdinals = storageOrdinals;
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
  public int getNextStorageOrdinal(final StorageOrdinalRecord storageOrdinal) {
    // TODO: @yohanfernando >> Look at the one we have in the storageOrdinal, pick the next
    //  in the list rather than this position based approach

    // use floor mod just in case of negative wrap around
    final var index = Math.floorMod(next, storageOrdinals.size());
    next++;
    return storageOrdinals.get(index);
  }

  @Override
  public Duration getNextRolloverDelay(final StorageOrdinalRecord ordinal) {
    // TODO: @yohanfernando >> set this based on config value
    return Duration.ofMillis(10_000);
  }
}
