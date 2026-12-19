/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatException;

import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.ColumnFamilyMetricsDoc;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DbKeyGeneratorTest {
  private static final int PARTITION_ID = 1;
  @TempDir private File tempFolder;
  private ZeebeDb<ZbColumnFamilies> db;
  private TransactionContext context;
  private DbKeyGenerator dbKeyGenerator;

  @BeforeEach
  void createDb() {
    db =
        new ZeebeRocksDbFactory<ZbColumnFamilies>(
                new RocksDbConfiguration(),
                new ConsistencyChecksSettings(true, true),
                new AccessMetricsConfiguration(AccessMetricsConfiguration.Kind.FINE),
                SimpleMeterRegistry::new)
            .createDb(tempFolder);
    context = db.createContext();
    dbKeyGenerator = new DbKeyGenerator(PARTITION_ID, db, context);
  }

  @AfterEach
  void closeDb() throws Exception {
    db.close();
  }

  @Test
  void shouldReadTheKeyOnlyOncePerBatchAfterChangingWriters() {
    // given: a follower advanced the key before handing the database to a new processor
    final var follower = new DbKeyGenerator(PARTITION_ID, db, db.createContext());
    final var last = Protocol.encodePartitionId(PARTITION_ID, 100L);
    follower.setKeyIfHigher(last);
    final var gets =
        db.getMeterRegistry()
            .get(ColumnFamilyMetricsDoc.LATENCY.getName())
            .tags("columnFamily", "KEY", "operation", "get")
            .timer();
    final var before = gets.count();

    // when
    context.runInTransaction(
        () -> {
          dbKeyGenerator.validateKey(last);
          dbKeyGenerator.validateKey(dbKeyGenerator.nextKey());
          dbKeyGenerator.nextKey();
        });
    context.runInTransaction(() -> dbKeyGenerator.validateKey(last + 2));

    // then
    assertThat(gets.count() - before).isEqualTo(2);
    assertThat(follower.getCurrentKey()).isEqualTo(last + 2);
  }

  @Test
  void shouldSeeACommitFromAnotherContextAfterReadingTheCurrentKey() throws Exception {
    // given
    final var other = new DbKeyGenerator(PARTITION_ID, db, db.createContext());
    dbKeyGenerator.nextKey();
    final var transaction = context.getCurrentTransaction();
    final var initial = dbKeyGenerator.getCurrentKey();

    // when
    final var first = other.nextKey();
    final var second = dbKeyGenerator.nextKey();
    transaction.commit();

    // then
    assertThat(first).isEqualTo(initial + 1);
    assertThat(second).isEqualTo(first + 1);
    assertThat(other.getCurrentKey()).isEqualTo(second);
  }

  @Test
  void shouldPreferTheStagedKeyOverAnExternalCommitUntilRollback() throws Exception {
    // given
    final var other = new DbKeyGenerator(PARTITION_ID, db, db.createContext());
    final var transaction = context.getCurrentTransaction();
    final var staged = dbKeyGenerator.nextKey();

    // when
    other.setKeyIfHigher(staged + 10);

    // then
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(staged);
    transaction.rollback();
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(staged + 10);
  }

  @Test
  void shouldSeeAnotherGeneratorAdvanceTheSameWriteBatch() {
    // given
    final var other = new DbKeyGenerator(PARTITION_ID, db, context);
    context.runInTransaction(
        () -> {
          final var first = dbKeyGenerator.nextKey();

          // when
          other.setKeyIfHigher(first + 10);

          // then
          assertThat(dbKeyGenerator.nextKey()).isEqualTo(first + 11);
          assertThat(other.getCurrentKey()).isEqualTo(first + 11);
        });
  }

  @Test
  void shouldDiscardStagedKeysOnRollbackAndReloadAfterCommit() throws Exception {
    // given
    final var transaction = context.getCurrentTransaction();
    final var first = dbKeyGenerator.nextKey();
    dbKeyGenerator.setKeyIfHigher(first + 10);
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(first + 10);

    // when
    transaction.rollback();

    // then
    context.runInTransaction(() -> assertThat(dbKeyGenerator.nextKey()).isEqualTo(first));
    final var other = new DbKeyGenerator(PARTITION_ID, db, db.createContext());
    other.nextKey();
    context.runInTransaction(() -> assertThat(dbKeyGenerator.nextKey()).isEqualTo(first + 2));
  }

  @Test
  void shouldSeeDeletionOfTheStagedKey() {
    // given
    final var keys =
        db.createColumnFamily(ZbColumnFamilies.KEY, context, new DbString(), new NextValue());
    final var latestKey = new DbString();
    latestKey.wrapString("latestKey");
    context.runInTransaction(
        () -> {
          final var first = dbKeyGenerator.nextKey();

          // when
          keys.deleteExisting(latestKey);

          // then
          assertThat(dbKeyGenerator.nextKey()).isEqualTo(first);
        });
  }

  @Test
  void shouldOverwriteKey() {
    // when
    dbKeyGenerator.overwriteKey(Protocol.encodePartitionId(PARTITION_ID, 1000L));
    final long nextKey = dbKeyGenerator.nextKey();

    // then
    assertThat(nextKey).isEqualTo(Protocol.encodePartitionId(PARTITION_ID, 1001L));
  }

  @Test
  void shouldSetMaxKey() {
    // when
    dbKeyGenerator.setMaxKeyValue(Protocol.encodePartitionId(PARTITION_ID, 1000L));

    // then
    assertThat(dbKeyGenerator.getMaxKeyValue())
        .isEqualTo(Protocol.encodePartitionId(PARTITION_ID, 1000L));
  }

  @Test
  void shouldFailIfKeyOfAnotherPartitionIsSet() {
    // given
    final long keyOfAnotherPartition = Protocol.encodePartitionId(PARTITION_ID + 1, 100);

    // when - then
    assertThatException()
        .isThrownBy(() -> dbKeyGenerator.setKeyIfHigher(keyOfAnotherPartition))
        .havingCause()
        .withMessageContaining(
            String.format(
                "Provided key %d does not belong to partition %d",
                keyOfAnotherPartition, Protocol.DEPLOYMENT_PARTITION));
  }

  @Test
  void shouldFailNextKeyGenerationWhenMaxKeyReached() {
    // given
    dbKeyGenerator.setMaxKeyValue(Protocol.encodePartitionId(PARTITION_ID, 1000L));
    dbKeyGenerator.overwriteKey(Protocol.encodePartitionId(PARTITION_ID, 1000L));

    // when
    assertThatException().isThrownBy(() -> dbKeyGenerator.nextKey());
  }

  @Test
  void shouldNotSetKeyIfGreaterThanMaxKey() {
    // given
    dbKeyGenerator.setMaxKeyValue(Protocol.encodePartitionId(PARTITION_ID, 1000L));
    final long currentKey = Protocol.encodePartitionId(PARTITION_ID, 50L);
    dbKeyGenerator.overwriteKey(currentKey);

    // when
    dbKeyGenerator.setKeyIfHigher(Protocol.encodePartitionId(PARTITION_ID, 2000L));

    // then
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(currentKey);
  }

  @Test
  void shouldGenerateSequentialKeys() {
    // given
    final long firstKey = dbKeyGenerator.nextKey();

    // when
    final long secondKey = dbKeyGenerator.nextKey();
    final long thirdKey = dbKeyGenerator.nextKey();

    // then
    assertThat(secondKey).isEqualTo(firstKey + 1);
    assertThat(thirdKey).isEqualTo(secondKey + 1);
    assertThat(Protocol.decodePartitionId(firstKey)).isEqualTo(PARTITION_ID);
    assertThat(Protocol.decodePartitionId(secondKey)).isEqualTo(PARTITION_ID);
    assertThat(Protocol.decodePartitionId(thirdKey)).isEqualTo(PARTITION_ID);
  }

  @Test
  void shouldSetKeyIfHigher() {
    // given
    dbKeyGenerator.nextKey(); // current key is 1
    final long higherKey = Protocol.encodePartitionId(PARTITION_ID, 100L);

    // when
    dbKeyGenerator.setKeyIfHigher(higherKey);

    // then
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(higherKey);
    assertThat(dbKeyGenerator.nextKey()).isEqualTo(higherKey + 1);
  }

  @Test
  void shouldNotSetKeyIfLower() {
    // given
    final long currentKey = Protocol.encodePartitionId(PARTITION_ID, 100L);
    dbKeyGenerator.overwriteKey(currentKey);
    final long lowerKey = Protocol.encodePartitionId(PARTITION_ID, 50L);

    // when
    dbKeyGenerator.setKeyIfHigher(lowerKey);

    // then
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(currentKey);
  }

  @Test
  void shouldFailOverwriteKeyWithWrongPartition() {
    // given
    final long keyOfAnotherPartition = Protocol.encodePartitionId(PARTITION_ID + 1, 100);

    // when - then
    assertThatException()
        .isThrownBy(() -> dbKeyGenerator.overwriteKey(keyOfAnotherPartition))
        .havingCause()
        .isInstanceOf(IllegalArgumentException.class)
        .withMessageContaining(
            String.format(
                "Provided key %d does not belong to partition %d",
                keyOfAnotherPartition, PARTITION_ID));
  }

  @Test
  void shouldFailOverwriteKeyExceedingMaxValue() {
    // given
    dbKeyGenerator.setMaxKeyValue(Protocol.encodePartitionId(PARTITION_ID, 1000L));
    final long keyExceedingMax = Protocol.encodePartitionId(PARTITION_ID, 2000L);

    // when - then
    assertThatException()
        .isThrownBy(() -> dbKeyGenerator.overwriteKey(keyExceedingMax))
        .havingCause()
        .isInstanceOf(IllegalArgumentException.class)
        .withMessageContaining(
            String.format(
                "Provided key %d exceeds the maximum allowed key value", keyExceedingMax));
  }

  @Test
  void shouldReturnNullWhenMaxKeyNotSet() {
    // when
    final Long maxKeyValue = dbKeyGenerator.getMaxKeyValue();

    // then
    assertThat(maxKeyValue).isNull();
  }

  @Test
  void shouldPersistMaxKeyValueAcrossInstances() {
    // given
    final long maxValue = Protocol.encodePartitionId(PARTITION_ID, 5000L);
    dbKeyGenerator.setMaxKeyValue(maxValue);

    // when - create new instance
    final DbKeyGenerator newGenerator = new DbKeyGenerator(PARTITION_ID, db, db.createContext());

    // then
    assertThat(newGenerator.getMaxKeyValue()).isEqualTo(maxValue);
  }

  @Test
  void shouldGenerateKeysUpToMaxValue() {
    // given
    final long maxValue = Protocol.encodePartitionId(PARTITION_ID, 10L);
    dbKeyGenerator.setMaxKeyValue(maxValue);
    dbKeyGenerator.overwriteKey(Protocol.encodePartitionId(PARTITION_ID, 8L));

    // when - then
    assertThat(dbKeyGenerator.nextKey()).isEqualTo(Protocol.encodePartitionId(PARTITION_ID, 9L));
    assertThat(dbKeyGenerator.nextKey()).isEqualTo(Protocol.encodePartitionId(PARTITION_ID, 10L));
    assertThatException().isThrownBy(() -> dbKeyGenerator.nextKey());
  }

  @Test
  void shouldSetKeyIfHigherRespectingMaxValue() {
    // given
    dbKeyGenerator.setMaxKeyValue(Protocol.encodePartitionId(PARTITION_ID, 1000L));
    final long currentKey = Protocol.encodePartitionId(PARTITION_ID, 50L);
    dbKeyGenerator.overwriteKey(currentKey);
    final long validHigherKey = Protocol.encodePartitionId(PARTITION_ID, 500L);

    // when
    dbKeyGenerator.setKeyIfHigher(validHigherKey);

    // then
    assertThat(dbKeyGenerator.getCurrentKey()).isEqualTo(validHigherKey);
  }
}
