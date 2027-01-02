/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalPartitionState;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalPartitionIntent;

/**
 * Sets the stored storage ordinal to {@code CLOSED} and removes the active pointer of its scope, if
 * that pointer points to it.
 */
public final class StorageOrdinalPartitionClosedV1Applier
    implements TypedEventApplier<StorageOrdinalPartitionIntent, StorageOrdinalPartitionRecord> {

  private final MutableStorageOrdinalPartitionState ordinalPartitionState;

  public StorageOrdinalPartitionClosedV1Applier(
      final MutableStorageOrdinalPartitionState ordinalPartitionState) {
    this.ordinalPartitionState = ordinalPartitionState;
  }

  @Override
  public void applyState(final long key, final StorageOrdinalPartitionRecord value) {
    ordinalPartitionState.closeStorageOrdinal(value);
    ordinalPartitionState.removeActiveStorageOrdinal(value);
  }
}
