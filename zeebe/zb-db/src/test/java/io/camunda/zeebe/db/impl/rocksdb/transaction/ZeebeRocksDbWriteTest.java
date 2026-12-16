/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.camunda.zeebe.db.impl.DbBytes;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DefaultColumnFamily;
import io.camunda.zeebe.db.impl.DefaultZeebeDbFactory;
import java.io.File;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ZeebeRocksDbWriteTest {

  @Test
  void shouldUseBytesWrittenWithoutRecomputingLength(@TempDir final File directory)
      throws Exception {
    // given
    final var factory = DefaultZeebeDbFactory.<DefaultColumnFamily>getDefaultFactory();
    try (final var db = factory.createDb(directory)) {
      final var key = new DbLong();
      final var cf =
          db.createColumnFamily(
              DefaultColumnFamily.DEFAULT, db.createContext(), key, new DbBytes());
      final var bytes = new DbBytes();
      // Count only calls made by the column family, not those inside DbBytes.write().
      final var value = mock(DbBytes.class, delegatesTo(bytes));

      // when
      bytes.wrapBytes(new byte[] {1, 2, 3});
      cf.insert(key, value);
      bytes.wrapBytes(new byte[] {4});
      cf.update(key, value);

      // then
      assertThat(cf.get(key).getBytes()).containsExactly(4);

      // when
      bytes.wrapBytes(new byte[] {5, 6});
      cf.upsert(key, value);

      // then
      assertThat(cf.get(key).getBytes()).containsExactly(5, 6);
      verify(value, never()).getLength();
    }
  }
}
