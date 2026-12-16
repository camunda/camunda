/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static io.camunda.zeebe.db.impl.ZeebeDbConstants.ZB_DB_BYTE_ORDER;
import static io.camunda.zeebe.util.buffer.BufferUtil.startsWith;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;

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

    // Probe the entire family, not the caller's key or sub-prefix. A concurrent put must win
    // even if it is still in a write batch and therefore invisible to this iterator.
    final var prefix = ByteBuffer.allocate(Long.BYTES).order(ZB_DB_BYTE_ORDER).putLong(id).array();
    try (final var options = new ReadOptions().setTotalOrderSeek(true);
        final var iterator = db.newIterator(handle, options)) {
      iterator.seek(prefix);
      iterator.status();
      final var firstKey = iterator.isValid() ? iterator.key() : null;
      final boolean empty =
          firstKey == null || !startsWith(prefix, 0, prefix.length, firstKey, 0, firstKey.length);
      states.compareAndSet(id, UNKNOWN, empty ? EMPTY : MAY_HAVE_DATA);
      return states.get(id) == EMPTY;
    } catch (final RocksDBException e) {
      // An unsuccessful probe proves nothing. Fall back to the requested operation.
      return false;
    }
  }
}
