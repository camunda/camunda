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
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;

/**
 * Stores the issued storage ordinal and makes it the active one of its scope. It replaces earlier
 * entries for the same ordinal or scope.
 */
public final class StorageOrdinalManagementRolledOverV1Applier
    implements TypedEventApplier<StorageOrdinalManagementIntent, StorageOrdinalManagementRecord> {

  private final MutableStorageOrdinalManagementState ordinalManagementState;

  public StorageOrdinalManagementRolledOverV1Applier(
      final MutableStorageOrdinalManagementState ordinalManagementState) {
    this.ordinalManagementState = ordinalManagementState;
  }

  @Override
  public void applyState(final long key, final StorageOrdinalManagementRecord value) {
    ordinalManagementState.createStorageOrdinal(value);
    ordinalManagementState.setActiveStorageOrdinal(value);
  }
}
