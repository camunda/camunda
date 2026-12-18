/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.writebehind;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.db.TransactionOperation;
import io.camunda.zeebe.db.ZeebeDbTransaction;
import java.util.concurrent.ConcurrentSkipListMap;
import org.jspecify.annotations.Nullable;

/**
 * Transaction of one context. Buffers its writes as held values and hands them to the store on
 * commit.
 *
 * <p>The buffer is a skip list rather than a tree map because iteration over it must tolerate
 * writes from the visitor (delete while iterating).
 */
final class WriteBehindTransaction implements ZeebeDbTransaction {

  private static final Version<HeldValue> DELETED = new Version<>(null, 0);
  // a delete of a key that this transaction inserted: the committed state doesn't have the key
  private static final Version<HeldValue> DELETED_ABSENT = new Version<>(null, 0, null, true);

  private final WriteBehindStore<RawKey, HeldValue, DbValue> store;
  private final ConcurrentSkipListMap<RawKey, Version<HeldValue>> writes =
      new ConcurrentSkipListMap<>();
  private boolean inCurrentTransaction;

  WriteBehindTransaction(final WriteBehindStore<RawKey, HeldValue, DbValue> store) {
    this.store = store;
  }

  /** Buffers a write; the transaction takes ownership of {@code value}. */
  void put(final RawKey key, final HeldValue value) {
    final var previous = writes.put(key, new Version<>(value, 0));
    if (previous != null && previous.absentBefore()) {
      // the transaction inserted the key earlier, so the committed state still doesn't have it
      writes.put(key, new Version<>(value, 0, null, true));
    }
  }

  /**
   * Buffers the write of a key that the caller guarantees has no value, as {@link
   * io.camunda.zeebe.db.ColumnFamily#insert} requires. The transaction takes ownership of {@code
   * value}. The store uses the guarantee to skip the storage lookup when it flushes a later delete
   * of the key.
   */
  void insert(final RawKey key, final HeldValue value) {
    final var previous = writes.put(key, new Version<>(value, 0, null, true));
    if (previous != null && !previous.absentBefore()) {
      // the transaction deleted a committed value first: the committed state has the key
      writes.put(key, new Version<>(value, 0));
    }
  }

  void delete(final RawKey key) {
    final var previous = writes.put(key, DELETED);
    if (previous != null && previous.absentBefore()) {
      writes.put(key, DELETED_ABSENT);
    }
  }

  /**
   * The value that this transaction sees, or null if there is none. Shared: callers must copy it.
   */
  @Nullable HeldValue get(final RawKey key) {
    final var own = writes.get(key);
    if (own != null) {
      return own.value();
    }
    return store.get(key);
  }

  boolean exists(final RawKey key) {
    final var own = writes.get(key);
    if (own != null) {
      return !own.isTombstone();
    }
    return store.exists(key);
  }

  /** A cursor over every key that starts with the prefix, including this transaction's writes. */
  MergingCursor<RawKey, HeldValue, DbValue> newCursor(final byte[] prefix) {
    return new MergingCursor<>(writes, store, RawBackend.prefixRange(prefix, prefix.length));
  }

  /** Call it before a scan of a column family, so that the scan can use its key index. */
  void prepareScan(final long columnFamily) {
    store.prepareKeyIndex(columnFamily);
  }

  void resetTransaction() {
    writes.clear();
    inCurrentTransaction = true;
  }

  boolean isInCurrentTransaction() {
    return inCurrentTransaction;
  }

  @Override
  public void run(final TransactionOperation operations) throws Exception {
    operations.run();
  }

  @Override
  public void commit() {
    commitInternal();
  }

  @Override
  public void rollback() {
    rollbackInternal();
  }

  void commitInternal() {
    inCurrentTransaction = false;
    if (writes.isEmpty()) {
      store.ensureUsable();
      return;
    }

    final var keys = new RawKey[writes.size()];
    final @Nullable HeldValue[] values = new HeldValue[keys.length];
    final var absentBefore = new boolean[keys.length];
    int i = 0;
    for (final var entry : writes.entrySet()) {
      final var write = entry.getValue();
      keys[i] = entry.getKey();
      values[i] = write.value();
      absentBefore[i] = write.absentBefore();
      i++;
    }
    store.commit(keys, values, absentBefore);
    // only after success: the stream processor retries a failed commit with the same writes
    writes.clear();
  }

  void rollbackInternal() {
    inCurrentTransaction = false;
    writes.clear();
  }
}
