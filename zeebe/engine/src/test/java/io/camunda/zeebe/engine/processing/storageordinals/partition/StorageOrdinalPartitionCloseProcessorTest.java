/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.partition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.StorageOrdinalPartitionState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedPartitionStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalPartitionIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class StorageOrdinalPartitionCloseProcessorTest {

  private static final long KEY = 42L;
  private static final int PARTITION_ID = 3;
  private static final String SCOPE = "global";
  private static final String OTHER_SCOPE = "key:42";

  private final StorageOrdinalPartitionState partitionState =
      mock(StorageOrdinalPartitionState.class);
  private final StateWriter stateWriter = mock(StateWriter.class);
  private final TypedRejectionWriter rejectionWriter = mock(TypedRejectionWriter.class);

  private StorageOrdinalPartitionCloseProcessor processor;

  @BeforeEach
  void setUp() {
    final var writers = mock(Writers.class);
    when(writers.state()).thenReturn(stateWriter);
    when(writers.rejection()).thenReturn(rejectionWriter);

    processor =
        new StorageOrdinalPartitionCloseProcessor(
            new StorageOrdinalPartitionBehaviours(partitionState, PARTITION_ID), writers);
  }

  @Test
  void shouldCloseActiveStorageOrdinalOfScope() {
    // given a command whose values differ from the stored storage ordinal
    givenActive(77, SCOPE);
    final var value =
        close(77)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setTransitionedAt(2000L)
            .setPartitionId(9)
            .setReplacedStorageOrdinal(5);

    // when
    processor.processRecord(command(value));

    // then the event has the stored values, and only the time of the close from the command
    final var closed = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), closed.capture());
    verifyNoMoreInteractions(stateWriter);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());

    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(77);
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getTransitionedAt()).isEqualTo(2000L);
    assertThat(closed.getValue().getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(closed.getValue().getReplacedStorageOrdinal()).isEqualTo(-1);
  }

  @Test
  void shouldCloseLowestStorageOrdinal() {
    // given the lowest storage ordinal that the management issues
    givenActive(1, SCOPE);

    // when
    processor.processRecord(command(close(1)));

    // then
    verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), any(RecordValue.class));
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0})
  void shouldRejectCloseOfStorageOrdinalThatIsNotGreaterThanZero(final int storageOrdinal) {
    // given a value that the management does not issue, which is active and stored, so that only
    // the check of the value rejects the command
    givenActive(storageOrdinal, SCOPE);
    final var command = command(close(storageOrdinal));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command,
        RejectionType.INVALID_ARGUMENT,
        "Expected the storage ordinal to close to be greater than 0, but it is " + storageOrdinal);
  }

  @Test
  void shouldRejectCloseWhenScopeHasNoActiveStorageOrdinal() {
    // given
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be 77, but it is none");
  }

  @Test
  void shouldRejectCloseWhenScopeHasAnotherActiveStorageOrdinal() {
    // given a late close for 77, after 88 replaced it as the active storage ordinal of the scope.
    // The operation 77 is closed at this point. It is stored as ACTIVE here, so that only the
    // check of the active storage ordinal of the scope can reject the command, and not the check
    // of the status.
    givenActive(88, SCOPE);
    givenStored(77, StorageOrdinalStatus.ACTIVE, SCOPE);
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be 77, but it is 88");
  }

  @Test
  void shouldRejectCloseWhenStorageOrdinalIsActiveOnlyInAnotherScope() {
    // given
    givenActive(77, OTHER_SCOPE);
    final var command = command(close(77));

    // when a command for the scope of the test comes
    processor.processRecord(command);

    // then the storage ordinal stays active in the other scope
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be 77, but it is none");
  }

  @Test
  void shouldRejectCloseWhenStorageOrdinalIsNotInTheState() {
    // given an active pointer without a stored storage ordinal
    when(partitionState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(77));
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(command, "Expected to find the storage ordinal 77 in the state, but it is not");
  }

  @Test
  void shouldRejectCloseWhenStorageOrdinalIsClosedAlready() {
    // given
    givenStored(77, StorageOrdinalStatus.CLOSED, SCOPE);
    when(partitionState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(77));
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the storage ordinal 77 to have the status ACTIVE, but it is CLOSED");
  }

  private static StorageOrdinalPartitionRecord close(final int storageOrdinal) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storageOrdinal)
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setTransitionedAt(1000L)
        .setIssuedByStrategyScope(SCOPE);
  }

  private void verifyRejection(
      final TypedRecord<StorageOrdinalPartitionRecord> command, final String reason) {
    verifyRejection(command, RejectionType.INVALID_STATE, reason);
  }

  private void verifyRejection(
      final TypedRecord<StorageOrdinalPartitionRecord> command,
      final RejectionType rejectionType,
      final String reason) {
    verify(rejectionWriter).appendRejection(command, rejectionType, reason);
    verifyNoMoreInteractions(rejectionWriter);
    verify(stateWriter, never())
        .appendFollowUpEvent(anyLong(), any(Intent.class), any(RecordValue.class));
  }

  private void givenStored(
      final int storageOrdinal, final StorageOrdinalStatus status, final String scope) {
    when(partitionState.getStorageOrdinal(storageOrdinal))
        .thenReturn(
            Optional.of(
                new PersistedPartitionStorageOrdinal()
                    .setStorageOrdinal(storageOrdinal)
                    .setStatus(status)
                    .setTransitionedAt(500L)
                    .setIssuedByStrategyScope(scope)));
  }

  private void givenActive(final int storageOrdinal, final String scope) {
    givenStored(storageOrdinal, StorageOrdinalStatus.ACTIVE, scope);
    when(partitionState.maybeActiveStorageOrdinalByStrategyScope(scope))
        .thenReturn(OptionalInt.of(storageOrdinal));
  }

  @SuppressWarnings("unchecked")
  private static TypedRecord<StorageOrdinalPartitionRecord> command(
      final StorageOrdinalPartitionRecord value) {
    final TypedRecord<StorageOrdinalPartitionRecord> command = mock(TypedRecord.class);
    when(command.getValue()).thenReturn(value);
    when(command.getKey()).thenReturn(KEY);
    return command;
  }
}
