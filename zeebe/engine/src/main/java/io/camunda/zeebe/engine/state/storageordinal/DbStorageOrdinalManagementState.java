/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalManagementState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;

/**
 * Stores the cluster view of the storage ordinals and the storage ordinal that is active for each
 * scope in two column families.
 */
public class DbStorageOrdinalManagementState
    extends DbStorageOrdinalState<StorageOrdinalManagementRecord, PersistedManagementStorageOrdinal>
    implements MutableStorageOrdinalManagementState {

  public DbStorageOrdinalManagementState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    super(
        zeebeDb,
        transactionContext,
        ZbColumnFamilies.STORAGE_ORDINAL_MANAGEMENT_ORDINALS,
        ZbColumnFamilies.STORAGE_ORDINAL_MANAGEMENT_ACTIVE_ORDINALS,
        PersistedManagementStorageOrdinal::new);
  }

  @Override
  protected void wrap(
      final PersistedManagementStorageOrdinal persistedOrdinal,
      final StorageOrdinalManagementRecord storageOrdinalRecord) {
    persistedOrdinal.wrap(storageOrdinalRecord);
  }

  @Override
  protected void setClosed(final PersistedManagementStorageOrdinal persistedOrdinal) {
    persistedOrdinal.setStatus(StorageOrdinalStatus.CLOSED);
  }
}
