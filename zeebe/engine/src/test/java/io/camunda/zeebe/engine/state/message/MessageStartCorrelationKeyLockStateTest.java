/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.message;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.ZeebeDbInconsistentException;
import io.camunda.zeebe.db.impl.DbBytes;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.mutable.MutableMessageState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.test.util.MsgPackUtil;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(ProcessingStateExtension.class)
public final class MessageStartCorrelationKeyLockStateTest {

  private static final String TENANT_A = "tenant-a";
  private static final String TENANT_B = "tenant-b";
  private static final DirectBuffer PROCESS = wrapString("process");
  private static final DirectBuffer KEY = wrapString("key");
  private static final long INSTANCE = 1L;
  private static final long OTHER_INSTANCE = 2L;

  private MutableMessageState messageState;
  private MutableProcessingState processingState;
  private ZeebeDb<ZbColumnFamilies> zeebeDb;
  private TransactionContext transactionContext;

  @BeforeEach
  void setUp() {
    messageState = processingState.getMessageState();
  }

  @Test
  void shouldNotBeLockedByDefault() {
    // when
    final var locked = messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY);

    // then
    assertThat(locked).isFalse();
  }

  @Test
  void shouldLockCorrelationKeyOnlyForItsTenant() {
    // when
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isTrue();
    assertThat(messageState.isCorrelationKeyLocked(TENANT_B, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldLockCorrelationKeyOnlyForItsProcessAndKey() {
    // when
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, wrapString("other"), KEY)).isFalse();
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, wrapString("other")))
        .isFalse();
  }

  @Test
  void shouldBeLockedForAllTenantsByOldLock() {
    // when
    messageState.putActiveProcessInstance(PROCESS, KEY);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isTrue();
    assertThat(messageState.isCorrelationKeyLocked(TENANT_B, PROCESS, KEY)).isTrue();
  }

  @Test
  void shouldReleaseLockOfItsHolder() {
    // given
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // when
    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldNotReleaseLockOfOtherTenant() {
    // given - tenant B holds no lock of its own, so it releases the lock without a tenant
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);
    messageState.putActiveProcessInstance(PROCESS, KEY);

    // when
    messageState.unlockCorrelationKey(TENANT_B, PROCESS, KEY, OTHER_INSTANCE);

    // then
    assertThat(messageState.hasTenantCorrelationKeyLock(TENANT_A, PROCESS, KEY)).isTrue();
    assertThat(messageState.isCorrelationKeyLocked(TENANT_B, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldNotReleaseLockOfOtherProcessInstance() {
    // given
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // when - there is no lock without a tenant either, which must not fail
    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, OTHER_INSTANCE);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isTrue();
  }

  @Test
  void shouldReleaseOldLock() {
    // given
    messageState.putActiveProcessInstance(PROCESS, KEY);

    // when
    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // then
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldReleaseOldAndNewLockByTheirOwnHolder(final boolean newHolderEndsFirst) {
    // given - a lock from before locks had a tenant, and a new lock for the same key
    messageState.putActiveProcessInstance(PROCESS, KEY);
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // when
    final var first = newHolderEndsFirst ? INSTANCE : OTHER_INSTANCE;
    final var second = newHolderEndsFirst ? OTHER_INSTANCE : INSTANCE;
    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, first);

    // then - the other lock is still there
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isTrue();

    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, second);
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldReplaceHolderWhenLockedAgain() {
    // given
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, OTHER_INSTANCE);

    // when
    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // then - only the latest holder can release the lock
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isTrue();

    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, OTHER_INSTANCE);
    assertThat(messageState.isCorrelationKeyLocked(TENANT_A, PROCESS, KEY)).isFalse();
  }

  @Test
  void shouldKeepStoredFormat() {
    // when
    messageState.lockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);

    // then - brokers of all versions have to agree on this, so it cannot change after a release
    assertThat(ZbColumnFamilies.MESSAGE_PROCESSES_ACTIVE_BY_TENANT_AND_CORRELATION_KEY.getValue())
        .isEqualTo(187);
    assertThat(storedLock("process", "key")).isEqualTo("{\"processInstanceKey\":1}");
  }

  @Test
  void shouldNotCopyUnknownFieldsToAnotherLock() {
    // given - a lock with a field that this version doesn't know
    final var lock = new DbBytes();
    lock.wrapBytes(MsgPackUtil.asMsgPack("{'processInstanceKey': 2, 'added': 42}").byteArray());
    lockColumnFamily().upsert(lockKey("process", "key"), lock);

    // when - that lock is read before another one is taken
    messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE);
    messageState.lockCorrelationKey(TENANT_A, PROCESS, wrapString("other"), INSTANCE);

    // then
    assertThat(storedLock("process", "other")).isEqualTo("{\"processInstanceKey\":1}");
  }

  @Test
  void shouldFailReleaseWithoutAnyLockAsBefore() {
    // when
    final var failure =
        catchThrowable(() -> messageState.unlockCorrelationKey(TENANT_A, PROCESS, KEY, INSTANCE));

    // then - released appliers call this, so it fails like before when consistency checks are on
    assertThat(failure).isInstanceOf(ZeebeDbInconsistentException.class);
  }

  private String storedLock(final String processId, final String correlationKey) {
    final var lock = lockColumnFamily().get(lockKey(processId, correlationKey));
    assertThat(lock).isNotNull();
    return MsgPackConverter.convertToJson(lock.getDirectBuffer());
  }

  private ColumnFamily<DbCompositeKey<DbString, DbCompositeKey<DbString, DbString>>, DbBytes>
      lockColumnFamily() {
    return zeebeDb.createColumnFamily(
        ZbColumnFamilies.MESSAGE_PROCESSES_ACTIVE_BY_TENANT_AND_CORRELATION_KEY,
        transactionContext,
        lockKey("", ""),
        new DbBytes());
  }

  /** The stored key of a lock of tenant A: tenant id, process id, correlation key. */
  private static DbCompositeKey<DbString, DbCompositeKey<DbString, DbString>> lockKey(
      final String processId, final String correlationKey) {
    final var tenantId = new DbString();
    tenantId.wrapString(TENANT_A);
    final var bpmnProcessId = new DbString();
    bpmnProcessId.wrapString(processId);
    final var key = new DbString();
    key.wrapString(correlationKey);
    return new DbCompositeKey<>(tenantId, new DbCompositeKey<>(bpmnProcessId, key));
  }
}
