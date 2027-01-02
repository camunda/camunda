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
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalPartitionState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;

/**
 * Stores the storage ordinals that one partition has, and the storage ordinal that is active for
 * each scope on that partition, in two column families.
 */
public class DbStorageOrdinalPartitionState
    extends DbStorageOrdinalState<StorageOrdinalPartitionRecord, PersistedPartitionStorageOrdinal>
    implements MutableStorageOrdinalPartitionState {

  public DbStorageOrdinalPartitionState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    super(
        zeebeDb,
        transactionContext,
        ZbColumnFamilies.STORAGE_ORDINAL_PARTITION_ORDINALS,
        ZbColumnFamilies.STORAGE_ORDINAL_PARTITION_ACTIVE_ORDINALS,
        PersistedPartitionStorageOrdinal::new);
  }

  @Override
  protected void wrap(
      final PersistedPartitionStorageOrdinal persistedOrdinal,
      final StorageOrdinalPartitionRecord storageOrdinalRecord) {
    persistedOrdinal.wrap(storageOrdinalRecord);
  }

  @Override
  protected void setClosed(final PersistedPartitionStorageOrdinal persistedOrdinal) {
    persistedOrdinal.setStatus(StorageOrdinalStatus.CLOSED);
  }
}
