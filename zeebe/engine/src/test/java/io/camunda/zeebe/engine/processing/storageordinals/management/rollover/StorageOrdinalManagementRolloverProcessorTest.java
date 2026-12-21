/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedManagementStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class StorageOrdinalManagementRolloverProcessorTest {

  private static final long NOW = 5000L;
  // the scheduler sets the times of the command before the processor gets it
  private static final long COMMAND_TIME = 4000L;
  private static final long KEY = 42L;
  private static final String SCOPE = "global";
  private static final String OTHER_SCOPE = "4";

  private final StorageOrdinalManagementState managementState =
      mock(StorageOrdinalManagementState.class);
  private final StateWriter stateWriter = mock(StateWriter.class);
  private final TypedRejectionWriter rejectionWriter = mock(TypedRejectionWriter.class);
  private final KeyGenerator keyGenerator = mock(KeyGenerator.class);

  private StorageOrdinalManagementRolloverProcessor processor;

  @BeforeEach
  void setUp() {
    final var writers = mock(Writers.class);
    when(writers.state()).thenReturn(stateWriter);
    when(writers.rejection()).thenReturn(rejectionWriter);
    when(keyGenerator.nextKey()).thenReturn(KEY);

    final var behaviours =
        new StorageOrdinalManagementBehaviours(
            managementState, List.of(), InstantSource.fixed(Instant.ofEpochMilli(NOW)));
    processor = new StorageOrdinalManagementRolloverProcessor(behaviours, writers, keyGenerator);
  }

  @Test
  void shouldRollOverFirstStorageOrdinalOfScope() {
    // given
    final var value = rollover(11, -1);

    // when
    processor.processRecord(command(value));

    // then
    verify(stateWriter).appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verify(stateWriter, never())
        .appendFollowUpEvent(
            anyLong(), eq(StorageOrdinalManagementIntent.CLOSED), any(RecordValue.class));
    verifyNoRejection();
  }

  @Test
  void shouldRollOverToLowestStorageOrdinal() {
    // given the lowest storage ordinal that the management issues
    final var value = rollover(1, -1);

    // when
    processor.processRecord(command(value));

    // then
    verify(stateWriter).appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verifyNoRejection();
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0})
  void shouldRejectRolloverToStorageOrdinalThatIsNotGreaterThanZero(final int storageOrdinal) {
    // given a value that the management does not issue, as the first storage ordinal of a scope,
    // so that only the check of the value rejects the command
    final var command = command(rollover(storageOrdinal, -1));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command,
        RejectionType.INVALID_ARGUMENT,
        "Expected the new storage ordinal to be greater than 0, but it is " + storageOrdinal);
  }

  @Test
  void shouldCloseReplacedStorageOrdinalBeforeTheRollover() {
    // given
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));
    when(managementState.getStorageOrdinal(11))
        .thenReturn(Optional.of(stored(11, StorageOrdinalStatus.ACTIVE)));
    final var value = rollover(22, 11);

    // when
    processor.processRecord(command(value));

    // then
    final var closed = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    final var order = inOrder(stateWriter);
    order
        .verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalManagementIntent.CLOSED), closed.capture());
    order
        .verify(stateWriter)
        .appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verify(keyGenerator).nextKey();
    verifyNoRejection();

    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getTransitionedAt()).isEqualTo(COMMAND_TIME);
    assertThat(closed.getValue().getClosedByStrategy()).isEqualTo("fixed");
    assertThat(closed.getValue().getCreatedAt()).isEqualTo(500L);
    assertThat(closed.getValue().getIssuedByStrategy()).isEqualTo("earlier");
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(closed.getValue().getReplacedStorageOrdinal()).isEqualTo(5);
  }

  @Test
  void shouldCloseNewStorageOrdinalInTheScopeThatStillHasItActive() {
    // given a new storage ordinal that is still active in another scope
    when(managementState.getStorageOrdinal(11))
        .thenReturn(Optional.of(stored(11, StorageOrdinalStatus.ACTIVE, OTHER_SCOPE)));
    final var value = rollover(11, -1);

    // when
    processor.processRecord(command(value));

    // then the other scope gives the storage ordinal up before the scope of the command gets it
    final var closed = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    final var order = inOrder(stateWriter);
    order
        .verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalManagementIntent.CLOSED), closed.capture());
    order
        .verify(stateWriter)
        .appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verify(keyGenerator).nextKey();
    verifyNoRejection();

    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(OTHER_SCOPE);
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getTransitionedAt()).isEqualTo(COMMAND_TIME);
    assertThat(closed.getValue().getClosedByStrategy()).isEqualTo("fixed");
    assertThat(closed.getValue().getCreatedAt()).isEqualTo(500L);
    assertThat(closed.getValue().getIssuedByStrategy()).isEqualTo("earlier");
  }

  @Test
  void shouldCloseReplacedStorageOrdinalBeforeTheNewOneOfAnotherScope() {
    // given an active storage ordinal of the scope, and a new one that is still active in another
    // scope
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(33));
    when(managementState.getStorageOrdinal(33))
        .thenReturn(Optional.of(stored(33, StorageOrdinalStatus.ACTIVE)));
    when(managementState.getStorageOrdinal(11))
        .thenReturn(Optional.of(stored(11, StorageOrdinalStatus.ACTIVE, OTHER_SCOPE)));
    final var value = rollover(11, 33);

    // when
    processor.processRecord(command(value));

    // then
    final var closed = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    final var order = inOrder(stateWriter);
    order
        .verify(stateWriter, times(2))
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalManagementIntent.CLOSED), closed.capture());
    order
        .verify(stateWriter)
        .appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verify(keyGenerator).nextKey();
    verifyNoRejection();

    assertThat(closed.getAllValues())
        .extracting(
            StorageOrdinalManagementRecord::getStorageOrdinal,
            StorageOrdinalManagementRecord::getIssuedByStrategyScope,
            StorageOrdinalManagementRecord::getStatus,
            StorageOrdinalManagementRecord::getTransitionedAt,
            StorageOrdinalManagementRecord::getClosedByStrategy)
        .containsExactly(
            tuple(33, SCOPE, StorageOrdinalStatus.CLOSED, COMMAND_TIME, "fixed"),
            tuple(11, OTHER_SCOPE, StorageOrdinalStatus.CLOSED, COMMAND_TIME, "fixed"));
  }

  @Test
  void shouldNotCloseNewStorageOrdinalThatIsClosedInAnotherScope() {
    // given
    when(managementState.getStorageOrdinal(11))
        .thenReturn(Optional.of(stored(11, StorageOrdinalStatus.CLOSED, OTHER_SCOPE)));
    final var value = rollover(11, -1);

    // when
    processor.processRecord(command(value));

    // then
    verify(stateWriter).appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verify(stateWriter, never())
        .appendFollowUpEvent(
            anyLong(), eq(StorageOrdinalManagementIntent.CLOSED), any(RecordValue.class));
    verifyNoRejection();
  }

  @Test
  void shouldNotCloseNewStorageOrdinalThatIsStoredAsActiveForTheSameScope() {
    // given a stored record of the new storage ordinal for the scope of the command, which is not
    // the active storage ordinal of that scope
    when(managementState.getStorageOrdinal(11))
        .thenReturn(Optional.of(stored(11, StorageOrdinalStatus.ACTIVE)));
    final var value = rollover(11, -1);

    // when
    processor.processRecord(command(value));

    // then
    verify(stateWriter).appendFollowUpEvent(KEY, StorageOrdinalManagementIntent.ROLLED_OVER, value);
    verify(stateWriter, never())
        .appendFollowUpEvent(
            anyLong(), eq(StorageOrdinalManagementIntent.CLOSED), any(RecordValue.class));
    verifyNoRejection();
  }

  @Test
  void shouldRejectFirstStorageOrdinalWhenScopeHasAnActiveOne() {
    // given
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));
    final var command = command(rollover(22, -1));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be none, but it is 11");
  }

  @Test
  void shouldRejectRolloverWhenScopeHasNoActiveStorageOrdinal() {
    // given
    final var command = command(rollover(22, 11));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be 11, but it is none");
  }

  @Test
  void shouldRejectRolloverWhenAnotherStorageOrdinalIsActive() {
    // given
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(33));
    final var command = command(rollover(22, 11));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be 11, but it is 33");
  }

  @Test
  void shouldRejectRolloverWhenReplacedStorageOrdinalIsNotStored() {
    // given an active pointer with no stored storage ordinal
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));
    final var command = command(rollover(22, 11));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected to find the replaced storage ordinal 11 in the state, but it is not");
  }

  @Test
  void shouldRejectRolloverWhenReplacedStorageOrdinalIsNotActive() {
    // given
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));
    when(managementState.getStorageOrdinal(11))
        .thenReturn(Optional.of(stored(11, StorageOrdinalStatus.CLOSED)));
    final var command = command(rollover(22, 11));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command,
        "Expected the replaced storage ordinal 11 to have the status ACTIVE, but it is CLOSED");
  }

  private void verifyRejection(
      final TypedRecord<StorageOrdinalManagementRecord> command, final String reason) {
    verifyRejection(command, RejectionType.INVALID_STATE, reason);
  }

  private void verifyRejection(
      final TypedRecord<StorageOrdinalManagementRecord> command,
      final RejectionType rejectionType,
      final String reason) {
    verify(rejectionWriter).appendRejection(command, rejectionType, reason);
    verify(stateWriter, never())
        .appendFollowUpEvent(anyLong(), any(Intent.class), any(RecordValue.class));
    verify(keyGenerator, never()).nextKey();
  }

  private void verifyNoRejection() {
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());
  }

  private static StorageOrdinalManagementRecord rollover(
      final int storageOrdinal, final int replacedStorageOrdinal) {
    return new StorageOrdinalManagementRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(COMMAND_TIME)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(COMMAND_TIME)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope(SCOPE)
        .setReplacedStorageOrdinal(replacedStorageOrdinal);
  }

  private static PersistedManagementStorageOrdinal stored(
      final int storageOrdinal, final StorageOrdinalStatus status) {
    return stored(storageOrdinal, status, SCOPE);
  }

  private static PersistedManagementStorageOrdinal stored(
      final int storageOrdinal, final StorageOrdinalStatus status, final String scope) {
    return new PersistedManagementStorageOrdinal()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(500L)
        .setStatus(status)
        .setTransitionedAt(500L)
        .setIssuedByStrategy("earlier")
        .setIssuedByStrategyScope(scope)
        .setReplacedStorageOrdinal(5);
  }

  @SuppressWarnings("unchecked")
  private static TypedRecord<StorageOrdinalManagementRecord> command(
      final StorageOrdinalManagementRecord value) {
    final TypedRecord<StorageOrdinalManagementRecord> command = mock(TypedRecord.class);
    when(command.getValue()).thenReturn(value);
    return command;
  }
}
