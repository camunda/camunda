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
  private static final String ACTIVE_ORDINAL_KEY_PREFIX = "ASO_";

  private final ColumnFamily<DbInt, PersistedStorageOrdinal> ordinalColumnFamily;
  private final DbInt ordinalKey = new DbInt();
  private final PersistedStorageOrdinal persistedOrdinal = new PersistedStorageOrdinal();

  private final ColumnFamily<DbString, DbInt> activeOrdinalColumnFamily;
  private final DbString activeOrdinalKey = new DbString();
  private final DbInt activeOrdinalValue = new DbInt();

  public DbStorageOrdinalManagementState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    ordinalColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.STORAGE_ORDINAL_MANAGEMENT_ORDINALS,
            transactionContext,
            ordinalKey,
            persistedOrdinal);

    activeOrdinalColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.STORAGE_ORDINAL_MANAGEMENT_ACTIVE_ORDINALS,
            transactionContext,
            activeOrdinalKey,
            activeOrdinalValue);
  }

  @Override
  public void createStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    // TODO: @yohanfernando >> check if there is one already, and update rather than overwrite
    ordinalKey.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    persistedOrdinal.wrap(storageOrdinalRecord);
    ordinalColumnFamily.upsert(ordinalKey, persistedOrdinal);
  }

  @Override
  public void setActiveStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    wrapActiveOrdinalKey(storageOrdinalRecord.getIssuedByStrategyScope());
    activeOrdinalValue.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    activeOrdinalColumnFamily.upsert(activeOrdinalKey, activeOrdinalValue);
  }

  @Override
  public void closeStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    ordinalKey.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    // the status is CLOSED whatever the record says
    persistedOrdinal.wrap(storageOrdinalRecord).setStatus(StorageOrdinalStatus.CLOSED);
    ordinalColumnFamily.upsert(ordinalKey, persistedOrdinal);
  }

  @Override
  public void removeActiveStorageOrdinal(final StorageOrdinalRecord storageOrdinalRecord) {
    // collect the keys of the active ordinals that point to this storage ordinal first,
    // a delete op during the scan would change the entries that the scan reads
    final int storageOrdinal = storageOrdinalRecord.getStorageOrdinal();
    final List<String> pendingDeleteKeys = new ArrayList<>();
    activeOrdinalColumnFamily.forEach(
        (pointerKey, activeOrdinal) -> {
          if (activeOrdinal.getValue() == storageOrdinal) {
            pendingDeleteKeys.add(pointerKey.toString());
          }
        });

    for (final String pointerKey : pendingDeleteKeys) {
      activeOrdinalKey.wrapString(pointerKey);
      activeOrdinalColumnFamily.deleteExisting(activeOrdinalKey);
    }
  }

  @Override
  public boolean hasManagementStorageOrdinal() {
    return !ordinalColumnFamily.isEmpty();
  }

  @Override
  public Optional<PersistedStorageOrdinal> getStorageOrdinal(final int storageOrdinal) {
    ordinalKey.wrapInt(storageOrdinal);
    return Optional.ofNullable(ordinalColumnFamily.get(ordinalKey))
        .map(PersistedStorageOrdinal::copy);
  }

  @Override
  public List<PersistedStorageOrdinal> getActiveStorageOrdinals() {
    final List<PersistedStorageOrdinal> persistedStorageOrdinals = new ArrayList<>();
    activeOrdinalColumnFamily.forEach(
        activeOrdinal -> {
          final PersistedStorageOrdinal storageOrdinal = ordinalColumnFamily.get(activeOrdinal);
          if (storageOrdinal != null) {
            persistedStorageOrdinals.add(storageOrdinal.copy());
          }
        });
    return persistedStorageOrdinals;
  }

  @Override
  public OptionalInt getActiveStorageOrdinal(final String scopeId) {
    wrapActiveOrdinalKey(scopeId);
    final DbInt value = activeOrdinalColumnFamily.get(activeOrdinalKey);
    return value == null ? OptionalInt.empty() : OptionalInt.of(value.getValue());
  }

  private void wrapActiveOrdinalKey(final String scopeId) {
    activeOrdinalKey.wrapString(ACTIVE_ORDINAL_KEY_PREFIX + scopeId);
  }
}
