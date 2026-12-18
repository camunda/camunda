/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbNil;
import io.camunda.zeebe.db.impl.DefaultColumnFamily;
import io.camunda.zeebe.db.impl.DefaultZeebeDbFactory;
import java.io.File;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksIterator;

final class ZeebeRocksDbIterationTest {

  private ZeebeDb<DefaultColumnFamily> zeebeDb;
  private TransactionalColumnFamily<DefaultColumnFamily, DbCompositeKey<DbLong, DbLong>, DbNil>
      columnFamily;
  private RocksIterator iterator;
  private DbLong firstKey;
  private DbLong secondKey;
  private DbCompositeKey<DbLong, DbLong> compositeKey;

  @BeforeEach
  void setup(@TempDir final File directory) {
    zeebeDb = DefaultZeebeDbFactory.<DefaultColumnFamily>getDefaultFactory().createDb(directory);

    firstKey = new DbLong();
    secondKey = new DbLong();
    compositeKey = new DbCompositeKey<>(firstKey, secondKey);
    columnFamily =
        Mockito.spy(
            (TransactionalColumnFamily)
                zeebeDb.createColumnFamily(
                    DefaultColumnFamily.DEFAULT,
                    zeebeDb.createContext(),
                    compositeKey,
                    DbNil.INSTANCE));

    Mockito.doAnswer(
            invocation -> {
              iterator = Mockito.spy((RocksIterator) invocation.callRealMethod());
              return iterator;
            })
        .when(columnFamily)
        .newIterator(Mockito.any(TransactionContext.class), Mockito.any(ReadOptions.class));
  }

  @AfterEach
  void tearDown() throws Exception {
    zeebeDb.close();
  }

  @Test
  void shouldCheckEmptinessWithoutReadingValuesOrAdvancing() {
    // given
    columnFamily.upsert(compositeKey, DbNil.INSTANCE);

    // when
    final var empty = columnFamily.isEmpty();

    // then
    assertThat(empty).isFalse();
    Mockito.verify(iterator, Mockito.never()).value();
    Mockito.verify(iterator, Mockito.never()).next();
  }

  @Test
  void shouldCountOnlyMatchingPrefixesWithoutMaterializingFullKeys() {
    // given
    firstKey.wrapLong(1);
    columnFamily.upsert(compositeKey, DbNil.INSTANCE);
    secondKey.wrapLong(2);
    columnFamily.upsert(compositeKey, DbNil.INSTANCE);
    firstKey.wrapLong(2);
    columnFamily.upsert(compositeKey, DbNil.INSTANCE);

    // when
    firstKey.wrapLong(1);
    final var count = columnFamily.countEqualPrefix(firstKey);

    // then
    assertThat(count).isEqualTo(2);
    Mockito.verify(iterator, Mockito.never()).key();
    Mockito.verify(iterator, Mockito.never()).value();
  }

  @Test
  void shouldStopWithoutAdvancingWhenVisitorReturnsFalse() {
    // given
    columnFamily.upsert(compositeKey, DbNil.INSTANCE);

    // when
    columnFamily.whileTrue((key, value) -> false);

    // then
    Mockito.verify(iterator).key();
    Mockito.verify(iterator, Mockito.never()).next();
  }

  @Test
  void shouldStopWithoutMovingBackWhenReverseVisitorReturnsFalse() {
    // given
    columnFamily.upsert(compositeKey, DbNil.INSTANCE);

    // when
    columnFamily.whileTrueReverse(compositeKey, (key, value) -> false);

    // then
    Mockito.verify(iterator).key();
    Mockito.verify(iterator, Mockito.never()).prev();
  }

  @Test
  void shouldStopIteratingAfterPrefixExceeded() {
    // given
    final long prefixes = 3;
    final long suffixes = 5;

    for (long prefix = 0; prefix < prefixes; prefix++) {
      firstKey.wrapLong(prefix);
      for (long suffix = 0; suffix < suffixes; suffix++) {
        secondKey.wrapLong(suffix);
        columnFamily.upsert(compositeKey, DbNil.INSTANCE);
      }
    }

    // when
    firstKey.wrapLong(1);
    columnFamily.whileEqualPrefix(firstKey, ((key, value) -> {}));

    // then
    Mockito.verify(iterator, Mockito.times((int) suffixes)).next();
  }
}
