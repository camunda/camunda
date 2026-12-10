/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalManagementState;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalIntent;

/**
 * Stores the issued storage ordinal and makes it the active one of its scope. It replaces earlier
 * entries for the same ordinal or scope.
 */
public final class StorageOrdinalRolledOverV1Applier
    implements TypedEventApplier<StorageOrdinalIntent, StorageOrdinalRecord> {

  private final MutableStorageOrdinalManagementState ordinalManagementState;

  public StorageOrdinalRolledOverV1Applier(
      final MutableStorageOrdinalManagementState ordinalManagementState) {
    this.ordinalManagementState = ordinalManagementState;
  }

  @Override
  public void applyState(final long key, final StorageOrdinalRecord value) {
    ordinalManagementState.createStorageOrdinal(value);
    ordinalManagementState.setActiveStorageOrdinal(value);
  }
}
