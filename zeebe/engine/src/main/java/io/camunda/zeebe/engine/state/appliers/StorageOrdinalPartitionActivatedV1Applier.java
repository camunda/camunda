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
 * Stores the storage ordinal on the partition and makes it the active one of its scope. It replaces
 * earlier entries for the same ordinal or scope.
 */
public final class StorageOrdinalPartitionActivatedV1Applier
    implements TypedEventApplier<StorageOrdinalPartitionIntent, StorageOrdinalPartitionRecord> {

  private final MutableStorageOrdinalPartitionState ordinalPartitionState;

  public StorageOrdinalPartitionActivatedV1Applier(
      final MutableStorageOrdinalPartitionState ordinalPartitionState) {
    this.ordinalPartitionState = ordinalPartitionState;
  }

  @Override
  public void applyState(final long key, final StorageOrdinalPartitionRecord value) {
    ordinalPartitionState.createStorageOrdinal(value);
    ordinalPartitionState.setActiveStorageOrdinal(value);
  }
}
