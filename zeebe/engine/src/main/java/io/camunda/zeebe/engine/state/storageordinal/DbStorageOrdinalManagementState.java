/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbInt;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalManagementState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Stores the storage ordinals and the storage ordinal that is active for each scope in two column
 * families.
 */
public class DbStorageOrdinalManagementState implements MutableStorageOrdinalManagementState {

  // prefix of the key that holds the active storage ordinal of a scope
  private static final String ACTIVE_STORAGE_ORDINAL_STATE_KEY_PREFIX = "ASO_";

  private final DbInt storageOrdinalKey = new DbInt();

  private final PersistedStorageOrdinal persistedStorageOrdinal = new PersistedStorageOrdinal();
  private final ColumnFamily<DbInt, PersistedStorageOrdinal> storageOrdinalColumnFamily;

  private final ColumnFamily<DbString, DbInt> activeStorageOrdinalStateColumnFamily;
  private final DbString activeStorageOrdinalStateKey = new DbString();
  private final DbInt activeStorageOrdinalValue = new DbInt();

  public DbStorageOrdinalManagementState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    storageOrdinalColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.STORAGE_ORDINAL_MANAGEMENT_STATE,
            transactionContext,
            storageOrdinalKey,
            persistedStorageOrdinal);

    activeStorageOrdinalStateColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.STORAGE_ORDINAL_ACTIVE_STATE,
            transactionContext,
            activeStorageOrdinalStateKey,
            activeStorageOrdinalValue);
  }

  @Override
  public void createStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    // TODO: @yohanfernando >> check if there is one already, and update rather than overwrite
    storageOrdinalKey.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    persistedStorageOrdinal.wrap(storageOrdinalRecord);
    storageOrdinalColumnFamily.upsert(storageOrdinalKey, persistedStorageOrdinal);
  }

  @Override
  public void setActiveStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    wrapActiveStorageOrdinalStateKey(storageOrdinalRecord.getIssuedByStrategyScope());
    activeStorageOrdinalValue.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    activeStorageOrdinalStateColumnFamily.upsert(
        activeStorageOrdinalStateKey, activeStorageOrdinalValue);
  }

  @Override
  public void closeStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    storageOrdinalKey.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    // the status is CLOSED whatever the record says
    persistedStorageOrdinal.wrap(storageOrdinalRecord).setStatus(StorageOrdinalStatus.CLOSED);
    storageOrdinalColumnFamily.upsert(storageOrdinalKey, persistedStorageOrdinal);
  }

  @Override
  public void removeActiveStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    // collect the active ordinals keys that that point to this storage ordinal first,
    // a delete op during the scan would change the entries that the scan reads
    final int storageOrdinal = storageOrdinalRecord.getStorageOrdinal();
    final List<String> pendingDeleteKeys = new ArrayList<>();
    activeStorageOrdinalStateColumnFamily.forEach((pointerKey, activeStorageOrdinal) -> {
      if (activeStorageOrdinal.getValue() == storageOrdinal) {
        pendingDeleteKeys.add(pointerKey.toString());
      }
    });

    for (final String pointerKey : pendingDeleteKeys) {
      activeStorageOrdinalStateKey.wrapString(pointerKey);
      activeStorageOrdinalStateColumnFamily.deleteExisting(activeStorageOrdinalStateKey);
    }
  }

  @Override
  public Optional<PersistedStorageOrdinal> getStorageOrdinal(final int storageOrdinal) {
    storageOrdinalKey.wrapInt(storageOrdinal);
    return Optional.ofNullable(storageOrdinalColumnFamily.get(storageOrdinalKey))
        .map(PersistedStorageOrdinal::copy);
  }

  @Override
  public List<PersistedStorageOrdinal> getActiveStorageOrdinals() {
    final List<PersistedStorageOrdinal> persistedStorageOrdinals = new ArrayList<>();
    activeStorageOrdinalStateColumnFamily.forEach(activeStorageOrdinal -> {
      final PersistedStorageOrdinal storageOrdinal =
          storageOrdinalColumnFamily.get(activeStorageOrdinal);
      if (storageOrdinal != null) {
        persistedStorageOrdinals.add(storageOrdinal.copy());
      }
    });
    return persistedStorageOrdinals;
  }

  @Override
  public OptionalInt getActiveStorageOrdinal(final String scopeId) {
    wrapActiveStorageOrdinalStateKey(scopeId);
    final DbInt value = activeStorageOrdinalStateColumnFamily.get(activeStorageOrdinalStateKey);
    return value == null ? OptionalInt.empty() : OptionalInt.of(value.getValue());
  }

  private void wrapActiveStorageOrdinalStateKey(final String scopeId) {
    activeStorageOrdinalStateKey.wrapString(ACTIVE_STORAGE_ORDINAL_STATE_KEY_PREFIX + scopeId);
  }
}
