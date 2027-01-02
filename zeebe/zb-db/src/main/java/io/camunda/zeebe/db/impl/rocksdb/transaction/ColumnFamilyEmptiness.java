/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static io.camunda.zeebe.db.impl.ZeebeDbConstants.ZB_DB_BYTE_ORDER;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.Slice;

/**
 * A logical column family can skip reads after we establish that it was empty and no transaction
 * has written to it. A put permanently disables the shortcut, even if it rolls back. All contexts
 * of one open database share this state; reopening a snapshot starts with no assumptions.
 */
final class ColumnFamilyEmptiness {
  private static final int UNKNOWN = 0;
  private static final int EMPTY = 1;
  private static final int MAY_HAVE_DATA = 2;

  // Bound the per-database cost to 1 KiB of entries. Other IDs always go through RocksDB.
  private final AtomicIntegerArray states = new AtomicIntegerArray(256);

  void beforePut(final byte[] key, final int length) {
    // Raw writes can target a different logical family than the handle used to write them.
    if (length >= Long.BYTES) {
      final long id = ByteBuffer.wrap(key).order(ZB_DB_BYTE_ORDER).getLong();
      if (id >= 0 && id < states.length() && states.get((int) id) != MAY_HAVE_DATA) {
        states.set((int) id, MAY_HAVE_DATA);
      }
    }
  }

  boolean isKnownEmpty(final RocksDB db, final ColumnFamilyHandle handle, final int id) {
    if (id < 0 || id >= states.length()) {
      return false;
    }
    final int state = states.get(id);
    if (state != UNKNOWN) {
      return state == EMPTY;
    }

    // The exclusive bound keeps the seek from scanning tombstones in later families.
    try (final var upperBound = new Slice(prefix(id + 1L));
        final var options =
            new ReadOptions()
                .setTotalOrderSeek(true)
                .setIterateUpperBound(upperBound)
                // Use the smallest nonzero budget: zero allows unlimited tombstone traversal.
                .setMaxSkippableInternalKeys(1);
        final var iterator = db.newIterator(handle, options)) {
      iterator.seek(prefix(id));
      iterator.status();
      // A concurrent put must win even if its write batch is invisible to this iterator.
      states.compareAndSet(id, UNKNOWN, iterator.isValid() ? MAY_HAVE_DATA : EMPTY);
      return states.get(id) == EMPTY;
    } catch (final RocksDBException e) {
      // An incomplete seek proves nothing. Don't repeat it on every read after a reopen.
      states.set(id, MAY_HAVE_DATA);
      return false;
    }
  }

  private static byte[] prefix(final long id) {
    return ByteBuffer.allocate(Long.BYTES).order(ZB_DB_BYTE_ORDER).putLong(id).array();
  }
}
