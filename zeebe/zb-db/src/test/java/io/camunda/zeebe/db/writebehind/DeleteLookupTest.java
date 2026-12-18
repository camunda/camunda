/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.writebehind;

import static io.camunda.zeebe.db.writebehind.TestValues.held;
import static io.camunda.zeebe.db.writebehind.TestValues.key;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.DbValue;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A delete of a key that the storage may hold costs the writer a storage lookup when it flushes. A
 * key that a transaction inserted is known to have had no value before, so a delete of it in the
 * same flush needs no lookup; any other delete still needs one, or the storage would keep the
 * deleted value.
 */
final class DeleteLookupTest {

  private final InMemoryRawDbAccess storage = new InMemoryRawDbAccess();
  private final CountingRawDbAccess counting = new CountingRawDbAccess(storage);
  private WriteBehindStore<RawKey, HeldValue, DbValue> store;

  @BeforeEach
  void setUp() {
    // a long delay, so that only awaitFlushed decides which commits share a flush
    store =
        new WriteBehindStore<>(
            new RawBackend(counting),
            WriteBehindConfiguration.defaults().withFlushDelay(Duration.ofHours(1)));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void shouldSkipLookupOfKeyInsertedAndDeletedInOneFlush() {
    // given
    insert(1);

    // when
    delete(1);
    store.awaitFlushed();

    // then
    assertThat(counting.mayExistLookups()).isZero();
    assertThat(inStorage(1)).isFalse();
  }

  @Test
  void shouldLookUpKeyInsertedInAnEarlierFlush() {
    // given
    insert(1);
    store.awaitFlushed();

    // when
    delete(1);
    store.awaitFlushed();

    // then
    assertThat(counting.mayExistLookups()).isOne();
    assertThat(inStorage(1)).isFalse();
  }

  @Test
  void shouldLookUpKeyThatWasNotInserted() {
    // given
    store.commit(new RawKey[] {key(1)}, new HeldValue[] {held(1)});
    store.awaitFlushed();
    store.commit(new RawKey[] {key(1)}, new HeldValue[] {held(2)});

    // when
    delete(1);
    store.awaitFlushed();

    // then
    assertThat(counting.mayExistLookups()).isOne();
    assertThat(inStorage(1)).isFalse();
  }

  @Test
  void shouldKeepKnownAbsenceWhenTransactionUpdatesWhatItInserted() {
    // given
    final var transaction = new WriteBehindTransaction(store);
    transaction.resetTransaction();
    transaction.insert(key(1), held(1));
    transaction.put(key(1), held(2));
    transaction.commitInternal();

    // when
    delete(1);
    store.awaitFlushed();

    // then
    assertThat(counting.mayExistLookups()).isZero();
    assertThat(inStorage(1)).isFalse();
  }

  @Test
  void shouldLookUpKeyThatTransactionDeletedBeforeItInserted() {
    // given
    store.commit(new RawKey[] {key(1)}, new HeldValue[] {held(1)});
    store.awaitFlushed();
    final var transaction = new WriteBehindTransaction(store);
    transaction.resetTransaction();
    transaction.delete(key(1));
    transaction.insert(key(1), held(2));
    transaction.commitInternal();

    // when
    delete(1);
    store.awaitFlushed();

    // then
    assertThat(counting.mayExistLookups()).isOne();
    assertThat(inStorage(1)).isFalse();
  }

  private void insert(final long id) {
    store.commit(new RawKey[] {key(id)}, new HeldValue[] {held(id)}, new boolean[] {true});
  }

  private void delete(final long id) {
    store.commit(new RawKey[] {key(id)}, new HeldValue[1]);
  }

  private boolean inStorage(final long id) {
    final var bytes = key(id).bytes();
    return storage.get(bytes, bytes.length) != null;
  }
}
