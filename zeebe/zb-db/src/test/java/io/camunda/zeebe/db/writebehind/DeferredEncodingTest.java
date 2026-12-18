/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.writebehind;

import static io.camunda.zeebe.db.writebehind.TestValues.hold;
import static io.camunda.zeebe.db.writebehind.TestValues.key;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.CopyableDbValue;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.db.impl.DbLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class DeferredEncodingTest {
  @Test
  void shouldOnlyEncodeSurvivingPutsAndKeepTheCachedSnapshotIsolated() {
    // given
    final var storage = new InMemoryRawDbAccess();
    final var writes = new AtomicInteger();
    final var source = new CountingValue(writes);
    final var target = new CountingValue(writes);
    try (final var store =
        new WriteBehindStore<RawKey, HeldValue, DbValue>(
            new RawBackend(storage), WriteBehindConfiguration.defaults())) {
      final var tx = new WriteBehindTransaction(store);
      tx.put(key(1), hold(source));
      tx.put(key(2), hold(source));
      tx.delete(key(2));
      source.value.wrapLong(42);
      tx.put(key(1), hold(source));
      source.value.wrapLong(43);

      // when
      tx.get(key(1)).copyInto(target);

      // then
      assertThat(target.value.getValue()).isEqualTo(42);
      assertThat(writes.get()).isZero();

      // when
      target.value.wrapLong(44);
      tx.commit();
      store.awaitFlushed();
      store.get(key(1)).copyInto(target);

      // then
      assertThat(target.value.getValue()).isEqualTo(42);
      assertThat(writes.get()).isOne();
      final var keyBytes = key(1).bytes();
      final var persisted = new DbLong();
      persisted.wrap(new UnsafeBuffer(storage.get(keyBytes, keyBytes.length)), 0, Long.BYTES);
      assertThat(persisted.getValue()).isEqualTo(42);
    }
  }

  @Test
  void shouldUseEncodedFormForAnotherValueTypeWithoutLosingTheSnapshot() {
    // given
    final var writes = new AtomicInteger();
    final var source = new CountingValue(writes);
    source.value.wrapLong(17);
    final var held = hold(source);
    final var other = new DbLong();

    // when
    held.copyInto(other);
    source.value.wrapLong(23);
    held.copyInto(source);

    // then
    assertThat(other.getValue()).isEqualTo(17);
    assertThat(source.value.getValue()).isEqualTo(17);
    assertThat(writes.get()).isOne();
  }

  private static final class CountingValue implements CopyableDbValue<CountingValue> {
    private final AtomicInteger writes;
    private final DbLong value = new DbLong();

    private CountingValue(final AtomicInteger writes) {
      this.writes = writes;
    }

    @Override
    public CountingValue copy() {
      final var copy = new CountingValue(writes);
      copy.copyFrom(this);
      return copy;
    }

    @Override
    public void copyFrom(final CountingValue source) {
      value.wrapLong(source.value.getValue());
    }

    @Override
    public int getLength() {
      return value.getLength();
    }

    @Override
    public int write(final MutableDirectBuffer buffer, final int offset) {
      writes.incrementAndGet();
      return value.write(buffer, offset);
    }

    @Override
    public void wrap(final DirectBuffer buffer, final int offset, final int length) {
      throw new AssertionError("Same-type reads should copy the snapshot directly");
    }
  }
}
