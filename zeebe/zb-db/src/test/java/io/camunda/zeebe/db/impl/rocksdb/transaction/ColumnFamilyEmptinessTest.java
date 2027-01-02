/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static io.camunda.zeebe.db.impl.ZeebeDbConstants.ZB_DB_BYTE_ORDER;
import static io.camunda.zeebe.protocol.ZbColumnFamilies.TIMERS;
import static io.camunda.zeebe.protocol.ZbColumnFamilies.VARIABLES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DefaultZeebeDbFactory;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration.MemoryAllocationStrategy;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;

final class ColumnFamilyEmptinessTest {

  @BeforeAll
  static void loadRocksDb() {
    RocksDB.loadLibrary();
  }

  @Test
  void shouldProbeOnlyOnceForAnUnusedFamily() throws Exception {
    // given
    final var db = mock(RocksDB.class);
    final var handle = mock(ColumnFamilyHandle.class);
    final var iterator = mock(RocksIterator.class);
    when(db.newIterator(eq(handle), any(ReadOptions.class)))
        .thenAnswer(
            invocation -> {
              final ReadOptions options = invocation.getArgument(1);
              try (final var bound = options.iterateUpperBound()) {
                assertThat(bound).isNotNull();
                assertThat(ByteBuffer.wrap(bound.data()).order(ZB_DB_BYTE_ORDER).getLong())
                    .isEqualTo(TIMERS.getValue() + 1L);
              }
              return iterator;
            });
    final var hints = new ColumnFamilyEmptiness();

    // when
    assertThat(hints.isKnownEmpty(db, handle, TIMERS.getValue())).isTrue();
    assertThat(hints.isKnownEmpty(db, handle, TIMERS.getValue())).isTrue();

    // then
    verify(db).newIterator(eq(handle), any(ReadOptions.class));
    verify(iterator).status();
    verify(iterator).close();
  }

  @Test
  void shouldNeitherTrustNorRepeatAFailedSeek() throws Exception {
    // given
    final var db = mock(RocksDB.class);
    final var handle = mock(ColumnFamilyHandle.class);
    final var iterator = mock(RocksIterator.class);
    when(db.newIterator(eq(handle), any(ReadOptions.class))).thenReturn(iterator);
    doThrow(new RocksDBException("seek failed")).when(iterator).status();
    final var hints = new ColumnFamilyEmptiness();

    // when
    assertThat(hints.isKnownEmpty(db, handle, TIMERS.getValue())).isFalse();
    assertThat(hints.isKnownEmpty(db, handle, TIMERS.getValue())).isFalse();

    // then
    verify(db).newIterator(eq(handle), any(ReadOptions.class));
  }

  @Test
  void shouldNotPublishAnEmptyProbeAfterAConcurrentPut() {
    // given
    final var db = mock(RocksDB.class);
    final var handle = mock(ColumnFamilyHandle.class);
    final var iterator = mock(RocksIterator.class);
    when(db.newIterator(eq(handle), any(ReadOptions.class))).thenReturn(iterator);
    final var hints = new ColumnFamilyEmptiness();
    final var prefix =
        ByteBuffer.allocate(Long.BYTES).order(ZB_DB_BYTE_ORDER).putLong(TIMERS.getValue()).array();
    when(iterator.isValid())
        .thenAnswer(
            ignored -> {
              // A writer invalidates the hint after the iterator has taken its snapshot.
              hints.beforePut(prefix, prefix.length);
              return false;
            });

    // when / then
    assertThat(hints.isKnownEmpty(db, handle, TIMERS.getValue())).isFalse();
    assertThat(hints.isKnownEmpty(db, handle, TIMERS.getValue())).isFalse();
  }

  @Test
  void shouldSeeTheFirstWriteAcrossContextsAndAfterReopeningASnapshot(@TempDir final Path dir)
      throws Exception {
    // given
    final var factory =
        DefaultZeebeDbFactory.<ZbColumnFamilies>getDefaultFactory(
            MemoryAllocationStrategy.PARTITION, 64L * 1024 * 1024);
    final var key = new DbLong();
    final var value = new DbLong();
    key.wrapLong(7);
    value.wrapLong(42);
    final var snapshot = dir.resolve("snapshot").toFile();
    try (final var db =
        (ZeebeTransactionDb<ZbColumnFamilies>) factory.createDb(dir.resolve("db").toFile())) {
      final var context = db.createContext();
      final var writer = db.createColumnFamily(TIMERS, context, new DbLong(), new DbLong());
      final var reader =
          db.createColumnFamily(TIMERS, db.createContext(), new DbLong(), new DbLong());
      assertThat(reader.isEmpty()).isTrue();
      assertThat(reader.get(key, DbLong::new)).isNull();

      // when
      final var transaction = context.getCurrentTransaction();
      writer.insert(key, value);

      // then
      assertThat(writer.get(key).getValue()).isEqualTo(42);
      assertThat(writer.countEqualPrefix(key)).isOne();
      assertThat(reader.exists(key)).isFalse();
      transaction.rollback();
      assertThat(writer.exists(key)).isFalse();

      writer.upsert(key, value);
      assertThat(reader.get(key, DbLong::new).getValue()).isEqualTo(42);
      // The unused VARIABLES prefix must be empty even with a committed key in a later family.
      assertThat(db.isKnownEmpty(VARIABLES.getValue())).isTrue();
      db.createSnapshot(snapshot);
    }

    try (final var reopened = (ZeebeTransactionDb<ZbColumnFamilies>) factory.createDb(snapshot)) {
      assertThat(reopened.isKnownEmpty(VARIABLES.getValue())).isTrue();
      final var reader =
          reopened.createColumnFamily(TIMERS, reopened.createContext(), new DbLong(), new DbLong());
      // A miss on a different key does not prove the family is empty.
      assertThat(reader.get(new DbLong())).isNull();
      assertThat(reader.count()).isOne();
      assertThat(reader.get(key).getValue()).isEqualTo(42);
    }
  }

  @Test
  void shouldFallBackToPointReadsAfterReopeningFamiliesWithManyTombstones(@TempDir final Path dir)
      throws Exception {
    // given
    final var factory =
        DefaultZeebeDbFactory.<ZbColumnFamilies>getDefaultFactory(
            MemoryAllocationStrategy.PARTITION, 64L * 1024 * 1024);
    final var snapshot = dir.resolve("snapshot").toFile();
    final var key = new DbLong();
    final var value = new DbLong();
    value.wrapLong(42);
    final int deletedKeys = 1_000;
    try (final var db =
        (ZeebeTransactionDb<ZbColumnFamilies>) factory.createDb(dir.resolve("db").toFile())) {
      final var context = db.createContext();
      final var variables = db.createColumnFamily(VARIABLES, context, new DbLong(), new DbLong());
      final var timers = db.createColumnFamily(TIMERS, context, new DbLong(), new DbLong());
      final var writes = context.getCurrentTransaction();
      for (int i = 0; i < deletedKeys; i++) {
        key.wrapLong(i);
        variables.upsert(key, value);
        timers.upsert(key, value);
      }
      key.wrapLong(deletedKeys);
      timers.upsert(key, value);
      writes.commit();
      // Keep the original values in a different SST so the deletes survive the checkpoint.
      db.flush();
      final var deletes = context.getCurrentTransaction();
      for (int i = 0; i < deletedKeys; i++) {
        key.wrapLong(i);
        variables.deleteIfExists(key);
        timers.deleteIfExists(key);
      }
      deletes.commit();
      db.createSnapshot(snapshot);
    }

    // when
    try (final var reopened = (ZeebeTransactionDb<ZbColumnFamilies>) factory.createDb(snapshot)) {
      final var context = reopened.createContext();
      final var variables =
          reopened.createColumnFamily(VARIABLES, context, new DbLong(), new DbLong());
      final var timers = reopened.createColumnFamily(TIMERS, context, new DbLong(), new DbLong());
      key.wrapLong(deletedKeys);

      // then
      assertThat(variables.get(key)).isNull();
      assertThat(reopened.isKnownEmpty(VARIABLES.getValue())).isFalse();
      assertThat(timers.get(key).getValue()).isEqualTo(42);
    }
  }

  @Test
  void shouldInvalidateTheEncodedFamilyOnRawPut(@TempDir final Path dir) throws Exception {
    // given
    final var factory =
        DefaultZeebeDbFactory.<ZbColumnFamilies>getDefaultFactory(
            MemoryAllocationStrategy.PARTITION, 64L * 1024 * 1024);
    try (final var db = (ZeebeTransactionDb<ZbColumnFamilies>) factory.createDb(dir.toFile())) {
      final var reader =
          db.createColumnFamily(TIMERS, db.createContext(), new DbLong(), new DbLong());
      final var raw = new RawTransactionalColumnFamily(db, ZbColumnFamilies.DEFAULT);
      final var key = new DbLong();
      key.wrapLong(7);
      final var bytes =
          ByteBuffer.allocate(2 * Long.BYTES)
              .order(ZB_DB_BYTE_ORDER)
              .putLong(TIMERS.getValue())
              .putLong(key.getValue())
              .array();
      final var value = ByteBuffer.allocate(Long.BYTES).order(ZB_DB_BYTE_ORDER).putLong(42).array();
      assertThat(reader.exists(key)).isFalse();

      // when
      final var transaction = (ZeebeTransaction) db.createContext().getCurrentTransaction();
      raw.rawPut(transaction, bytes, bytes.length, value, value.length);
      transaction.commit();

      // then
      assertThat(reader.get(key).getValue()).isEqualTo(42);
      assertThat(reader.count()).isOne();
    }
  }
}
