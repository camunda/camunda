/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbInt;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalState;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalLifecycleRelated;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Supplier;

/**
 * Stores the storage ordinals of one view and the storage ordinal that is active for each scope in
 * two column families. A subclass gives the two column families and says how a record becomes a
 * stored storage ordinal.
 *
 * @param <R> the type of the record that holds the storage ordinal and its lifecycle data
 * @param <P> the type that the state uses to store one storage ordinal
 */
public abstract class DbStorageOrdinalState<
        R extends StorageOrdinalLifecycleRelated, P extends UnpackedObject & DbValue>
    implements MutableStorageOrdinalState<R, P> {

  // prefix of the key that holds the active storage ordinal of a scope
  private static final String ACTIVE_ORDINAL_KEY_PREFIX = "ASO_";

  private final Supplier<P> persistedOrdinalSupplier;

  private final ColumnFamily<DbInt, P> ordinalColumnFamily;
  private final DbInt ordinalKey = new DbInt();
  private final P persistedOrdinal;

  private final ColumnFamily<DbString, DbInt> activeOrdinalColumnFamily;
  private final DbString activeOrdinalKey = new DbString();
  private final DbInt activeOrdinalValue = new DbInt();

  protected DbStorageOrdinalState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb,
      final TransactionContext transactionContext,
      final ZbColumnFamilies ordinalColumnFamilyName,
      final ZbColumnFamilies activeOrdinalColumnFamilyName,
      final Supplier<P> persistedOrdinalSupplier) {
    this.persistedOrdinalSupplier = persistedOrdinalSupplier;
    persistedOrdinal = persistedOrdinalSupplier.get();

    ordinalColumnFamily =
        zeebeDb.createColumnFamily(
            ordinalColumnFamilyName, transactionContext, ordinalKey, persistedOrdinal);

    activeOrdinalColumnFamily =
        zeebeDb.createColumnFamily(
            activeOrdinalColumnFamilyName,
            transactionContext,
            activeOrdinalKey,
            activeOrdinalValue);
  }

  /** Sets all the data of the record in the stored storage ordinal. */
  protected abstract void wrap(P persistedOrdinal, R storageOrdinalRecord);

  /** Sets the status of the stored storage ordinal to {@code CLOSED}. */
  protected abstract void setClosed(P persistedOrdinal);

  @Override
  public void createStorageOrdinal(final R storageOrdinalRecord) {
    ordinalKey.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    wrap(persistedOrdinal, storageOrdinalRecord);
    ordinalColumnFamily.upsert(ordinalKey, persistedOrdinal);
  }

  @Override
  public void setActiveStorageOrdinal(final R storageOrdinalRecord) {
    wrapActiveOrdinalKey(storageOrdinalRecord.getIssuedByStrategyScope());
    activeOrdinalValue.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    activeOrdinalColumnFamily.upsert(activeOrdinalKey, activeOrdinalValue);
  }

  @Override
  public void closeStorageOrdinal(final R storageOrdinalRecord) {
    ordinalKey.wrapInt(storageOrdinalRecord.getStorageOrdinal());
    // the status is CLOSED whatever the record says
    wrap(persistedOrdinal, storageOrdinalRecord);
    setClosed(persistedOrdinal);
    ordinalColumnFamily.upsert(ordinalKey, persistedOrdinal);
  }

  @Override
  public void removeActiveStorageOrdinal(final R storageOrdinalRecord) {
    // remove the active storage ordinal for the strategy scope of the given storage
    // ordinal (where the ids match), if active ordinal exists
    wrapActiveOrdinalKey(storageOrdinalRecord.getIssuedByStrategyScope());
    final DbInt result = activeOrdinalColumnFamily.get(activeOrdinalKey);
    if (result != null) {
      final int storageOrdinal = result.getValue();
      if (storageOrdinalRecord.getStorageOrdinal() == storageOrdinal) {
        activeOrdinalColumnFamily.deleteExisting(activeOrdinalKey);
      }
    }
  }

  @Override
  public Optional<P> getStorageOrdinal(final int storageOrdinal) {
    ordinalKey.wrapInt(storageOrdinal);
    return Optional.ofNullable(ordinalColumnFamily.get(ordinalKey)).map(this::copy);
  }

  @Override
  public List<P> getActiveStorageOrdinals() {
    final List<P> persistedStorageOrdinals = new ArrayList<>();
    activeOrdinalColumnFamily.forEach(
        activeOrdinal -> {
          final P storageOrdinal = ordinalColumnFamily.get(activeOrdinal);
          if (storageOrdinal != null) {
            persistedStorageOrdinals.add(copy(storageOrdinal));
          }
        });
    return persistedStorageOrdinals;
  }

  @Override
  public OptionalInt maybeActiveStorageOrdinalByStrategyScope(final String strategyScope) {
    wrapActiveOrdinalKey(strategyScope);
    final DbInt value = activeOrdinalColumnFamily.get(activeOrdinalKey);
    return value == null ? OptionalInt.empty() : OptionalInt.of(value.getValue());
  }

  private P copy(final P storageOrdinal) {
    final P copy = persistedOrdinalSupplier.get();
    copy.copyFrom(storageOrdinal);
    return copy;
  }

  private void wrapActiveOrdinalKey(final String strategyScope) {
    activeOrdinalKey.wrapString(ACTIVE_ORDINAL_KEY_PREFIX + strategyScope);
  }
}
