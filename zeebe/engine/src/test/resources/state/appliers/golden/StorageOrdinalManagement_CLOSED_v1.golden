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
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;

/**
 * Sets the stored storage ordinal to {@code CLOSED} and removes the active pointer of each scope
 * that points to it.
 */
public final class StorageOrdinalManagementClosedV1Applier
    implements TypedEventApplier<StorageOrdinalManagementIntent, StorageOrdinalRecord> {

  private final MutableStorageOrdinalManagementState ordinalManagementState;

  public StorageOrdinalManagementClosedV1Applier(
      final MutableStorageOrdinalManagementState ordinalManagementState) {
    this.ordinalManagementState = ordinalManagementState;
  }

  @Override
  public void applyState(final long key, final StorageOrdinalRecord value) {
    ordinalManagementState.closeStorageOrdinal(value);
    ordinalManagementState.removeActiveStorageOrdinal(value);
  }
}
