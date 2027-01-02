/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl.state;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.db.impl.rocksdb.transaction.DefaultTransactionContext;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import org.jspecify.annotations.Nullable;

public final class NextValueManager {

  private final long initialValue;

  private final ColumnFamily<DbString, NextValue> nextValueColumnFamily;
  private final DbString nextValueKey;
  private final NextValue nextValue = new NextValue();
  private final @Nullable DefaultTransactionContext keyContext;
  private long cachedVersion;
  private long cachedValue;

  public NextValueManager(
      final long initialValue,
      final ZeebeDb<ZbColumnFamilies> zeebeDb,
      final TransactionContext transactionContext,
      final ZbColumnFamilies columnFamily,
      final String key) {
    this.initialValue = initialValue;
    keyContext =
        columnFamily == ZbColumnFamilies.KEY
                && transactionContext instanceof DefaultTransactionContext context
            ? context
            : null;

    nextValueKey = new DbString();
    nextValueKey.wrapString(key);
    nextValueColumnFamily =
        zeebeDb.createColumnFamily(columnFamily, transactionContext, nextValueKey, nextValue);
  }

  public long getNextValue() {
    final long nextKey = getCurrentValue() + 1;
    writeValue(nextKey);
    return nextKey;
  }

  public void setValue(final String key, final long value) {
    cachedVersion = 0;
    nextValueKey.wrapString(key);
    writeValue(value);
  }

  private void writeValue(final long value) {
    nextValue.set(value);
    nextValueColumnFamily.upsert(nextValueKey, nextValue);
    cachedValue = value;
    cachedVersion = keyContext == null ? 0 : keyContext.keyVersion();
  }

  public long getCurrentValue() {
    // Sample before reading so a concurrent commit cannot give an older value its new version.
    final long version = keyContext == null ? 0 : keyContext.keyVersion();
    if (version == 0 || version != cachedVersion) {
      final NextValue readValue = nextValueColumnFamily.get(nextValueKey);
      cachedValue = readValue == null ? initialValue : readValue.get();
      cachedVersion = version;
    }
    return cachedValue;
  }
}
