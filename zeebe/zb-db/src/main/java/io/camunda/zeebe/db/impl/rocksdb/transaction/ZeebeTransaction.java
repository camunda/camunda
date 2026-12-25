/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static io.camunda.zeebe.db.impl.ZeebeDbConstants.ZB_DB_BYTE_ORDER;
import static io.camunda.zeebe.db.impl.rocksdb.transaction.RocksDbInternal.isRocksDbExceptionRecoverable;

import io.camunda.zeebe.db.TransactionOperation;
import io.camunda.zeebe.db.ZeebeDbException;
import io.camunda.zeebe.db.ZeebeDbTransaction;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import org.agrona.LangUtil;
import org.jspecify.annotations.Nullable;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatchWithIndex;
import org.rocksdb.WriteOptions;

public class ZeebeTransaction implements ZeebeDbTransaction, AutoCloseable {

  private static final VarHandle FAMILY_ID =
      MethodHandles.byteArrayViewVarHandle(long[].class, ZB_DB_BYTE_ORDER);

  private final long nativeHandle;
  private final long dbNativeHandle;
  private final WriteBatchWithIndex writeBatch;
  private final RocksDB db;
  private final WriteOptions writeOptions;
  private final ZeebeTransactionDb<?> transactionDb;

  private boolean inCurrentTransaction;
  private boolean writesKeys;
  private long localKeyVersion;

  ZeebeTransaction(
      final RocksDB db,
      final WriteOptions writeOptions,
      final ZeebeTransactionDb<?> transactionDb) {
    this.transactionDb = transactionDb;
    // overwriteKey=true collapses repeated writes for the same key into a single index entry.
    // This ensures the delta-only WriteBatchWithIndex#newIterator does not return duplicates per
    // key. While we don't use it, it's still good to be prepared for it, and there is no cost to
    // setting this flag.
    writeBatch = new WriteBatchWithIndex(true);
    this.db = db;
    this.writeOptions = writeOptions;
    try {
      // clear() uses placement new (Rep::Clear in write_batch_with_index.cc) — the native pointer
      // is stable across resets, so caching the handle here is safe for the object's lifetime.
      // If a future RocksDB upgrade changes clear() semantics, re-read the handle on each reset.
      nativeHandle = RocksDbInternal.nativeHandle.getLong(writeBatch);
      dbNativeHandle = RocksDbInternal.nativeHandle.getLong(db);
    } catch (final Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  public void put(
      final long columnFamilyHandle,
      final byte[] key,
      final int keyLength,
      final byte[] value,
      final int valueLength)
      throws Exception {
    final long familyId = beforeWrite(key, keyLength);
    transactionDb.beforePut(familyId);
    // WriteBatchWithIndex.put is an instance method; the receiver must be the first arg.
    try {
      RocksDbInternal.putWithHandle.invokeExact(
          writeBatch, nativeHandle, key, keyLength, value, valueLength, columnFamilyHandle);
    } catch (final Throwable e) {
      LangUtil.rethrowUnchecked(e);
    }
  }

  public byte @Nullable [] get(
      final long columnFamilyHandle,
      final long readOptionsHandle,
      final byte[] key,
      final int keyLength)
      throws Exception {
    try {
      return (byte[])
          RocksDbInternal.getWithHandle.invokeExact(
              nativeHandle, dbNativeHandle, readOptionsHandle, key, keyLength, columnFamilyHandle);
    } catch (final Throwable e) {
      LangUtil.rethrowUnchecked(e);
      return null; // unreachable
    }
  }

  public void delete(final long columnFamilyHandle, final byte[] key, final int keyLength)
      throws Exception {
    beforeWrite(key, keyLength);
    // WriteBatchWithIndex.delete is an instance method; the receiver must be the first arg.
    try {
      RocksDbInternal.removeWithHandle.invokeExact(
          writeBatch, nativeHandle, key, keyLength, columnFamilyHandle);
    } catch (final Throwable e) {
      LangUtil.rethrowUnchecked(e);
    }
  }

  public RocksIterator newIterator(final ReadOptions options, final ColumnFamilyHandle handle) {
    return writeBatch.newIteratorWithBase(handle, db.newIterator(handle, options));
  }

  private long beforeWrite(final byte[] key, final int length) {
    // Raw writes can target a different logical family than the handle used to write them.
    final long id = length >= Long.BYTES ? (long) FAMILY_ID.get(key, 0) : -1;
    if (id == ZbColumnFamilies.KEY.getValue()) {
      writesKeys = true;
      localKeyVersion++;
    }
    return id;
  }

  long keyVersion() {
    // Both counters only increase: the batch can change locally or another context can commit.
    return inCurrentTransaction ? localKeyVersion + transactionDb.keyCommits() : 0;
  }

  void resetTransaction() {
    writeBatch.clear();
    writesKeys = false;
    localKeyVersion++;
    inCurrentTransaction = true;
  }

  boolean isInCurrentTransaction() {
    return inCurrentTransaction;
  }

  @Override
  public void run(final TransactionOperation operations) throws Exception {
    try {
      operations.run();
    } catch (final RocksDBException rdbex) {
      final String errorMessage = "Unexpected error occurred during RocksDB transaction commit.";
      if (isRocksDbExceptionRecoverable(rdbex)) {
        throw new ZeebeDbException(errorMessage, rdbex);
      }
      throw rdbex;
    }
  }

  @Override
  public void commit() throws RocksDBException {
    try {
      commitInternal();
    } catch (final RocksDBException rdbex) {
      final String errorMessage = "Unexpected error occurred during RocksDB transaction commit.";
      if (isRocksDbExceptionRecoverable(rdbex)) {
        throw new ZeebeDbException(errorMessage, rdbex);
      }
      throw rdbex;
    }
  }

  @Override
  public void rollback() throws RocksDBException {
    try {
      rollbackInternal();
    } catch (final RocksDBException rdbex) {
      final String errorMessage = "Unexpected error occurred during RocksDB transaction rollback.";
      if (isRocksDbExceptionRecoverable(rdbex)) {
        throw new ZeebeDbException(errorMessage, rdbex);
      }
      throw rdbex;
    }
  }

  void commitInternal() throws RocksDBException {
    inCurrentTransaction = false;
    db.write(writeOptions, writeBatch);
    if (writesKeys) {
      transactionDb.onKeyCommit();
    }
    writeBatch.clear();
  }

  void rollbackInternal() throws RocksDBException {
    inCurrentTransaction = false;
    writeBatch.clear();
  }

  @Override
  public void close() {
    writeBatch.close();
  }
}
