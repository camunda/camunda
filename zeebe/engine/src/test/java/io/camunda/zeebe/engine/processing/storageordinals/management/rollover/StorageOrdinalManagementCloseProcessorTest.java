/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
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
import java.time.InstantSource;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

final class StorageOrdinalManagementCloseProcessorTest {

  private static final long KEY = 42L;
  private static final String SCOPE = "4";

  private final StorageOrdinalManagementState managementState =
      mock(StorageOrdinalManagementState.class);
  private final StateWriter stateWriter = mock(StateWriter.class);
  private final TypedRejectionWriter rejectionWriter = mock(TypedRejectionWriter.class);
  private final KeyGenerator keyGenerator = mock(KeyGenerator.class);

  private StorageOrdinalManagementCloseProcessor processor;

  @BeforeEach
  void setUp() {
    final var writers = mock(Writers.class);
    when(writers.state()).thenReturn(stateWriter);
    when(writers.rejection()).thenReturn(rejectionWriter);
    when(keyGenerator.nextKey()).thenReturn(KEY);

    final var behaviours =
        new StorageOrdinalManagementBehaviours(managementState, List.of(), InstantSource.system());
    processor = new StorageOrdinalManagementCloseProcessor(behaviours, writers, keyGenerator);
  }

  @Test
  void shouldCloseActiveStorageOrdinalOfScope() {
    // given a command whose values differ from the stored storage ordinal
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(77));
    when(managementState.getStorageOrdinal(77))
        .thenReturn(Optional.of(stored(77, StorageOrdinalStatus.ACTIVE)));
    final var value =
        close(77)
            .setCreatedAt(999L)
            .setIssuedByStrategy("wrong")
            .setReplacedStorageOrdinal(9)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setTransitionedAt(2000L)
            .setClosedByStrategy("manual");

    // when
    processor.processRecord(command(value));

    // then the event has the stored values, and only the data of the close from the command
    final var closed = ArgumentCaptor.forClass(StorageOrdinalManagementRecord.class);
    verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalManagementIntent.CLOSED), closed.capture());
    verifyNoMoreInteractions(stateWriter);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());

    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(77);
    assertThat(closed.getValue().getCreatedAt()).isEqualTo(500L);
    assertThat(closed.getValue().getIssuedByStrategy()).isEqualTo("other");
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(closed.getValue().getReplacedStorageOrdinal()).isEqualTo(66);
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getTransitionedAt()).isEqualTo(2000L);
    assertThat(closed.getValue().getClosedByStrategy()).isEqualTo("manual");
  }

  @Test
  void shouldCloseLowestStorageOrdinal() {
    // given the lowest storage ordinal that the management issues
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(1));
    when(managementState.getStorageOrdinal(1))
        .thenReturn(Optional.of(stored(1, StorageOrdinalStatus.ACTIVE)));

    // when
    processor.processRecord(command(close(1)));

    // then
    verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalManagementIntent.CLOSED), any(RecordValue.class));
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());
  }

  @Test
  void shouldRejectCloseWhenScopeHasNoActiveStorageOrdinal() {
    // given
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope '4' to be 77, but it is none");
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0})
  void shouldRejectCloseOfStorageOrdinalThatIsNotGreaterThanZero(final int storageOrdinal) {
    // given a value that the management does not issue, which is active and stored, so that only
    // the check of the value rejects the command
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(storageOrdinal));
    when(managementState.getStorageOrdinal(storageOrdinal))
        .thenReturn(Optional.of(stored(storageOrdinal, StorageOrdinalStatus.ACTIVE)));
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
  void shouldRejectCloseWhenAnotherStorageOrdinalIsActive() {
    // given another storage ordinal that is active and stored, so that only the first check
    // rejects the command
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(88));
    when(managementState.getStorageOrdinal(88))
        .thenReturn(Optional.of(stored(88, StorageOrdinalStatus.ACTIVE)));
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope '4' to be 77, but it is 88");
  }

  @Test
  void shouldRejectCloseWhenStorageOrdinalIsNotStored() {
    // given an active pointer with no stored storage ordinal
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(77));
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(command, "Expected to find the storage ordinal 77 in the state, but it is not");
  }

  @Test
  void shouldRejectCloseWhenStorageOrdinalIsNotActive() {
    // given
    when(managementState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(77));
    when(managementState.getStorageOrdinal(77))
        .thenReturn(Optional.of(stored(77, StorageOrdinalStatus.CLOSED)));
    final var command = command(close(77));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the storage ordinal 77 to have the status ACTIVE, but it is CLOSED");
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
    verifyNoMoreInteractions(rejectionWriter);
    verify(stateWriter, never())
        .appendFollowUpEvent(anyLong(), any(Intent.class), any(RecordValue.class));
    verify(keyGenerator, never()).nextKey();
  }

  private static StorageOrdinalManagementRecord close(final int storageOrdinal) {
    return new StorageOrdinalManagementRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(500L)
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setTransitionedAt(1000L)
        .setIssuedByStrategy("other")
        .setIssuedByStrategyScope(SCOPE);
  }

  private static PersistedManagementStorageOrdinal stored(
      final int storageOrdinal, final StorageOrdinalStatus status) {
    return new PersistedManagementStorageOrdinal()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(500L)
        .setStatus(status)
        .setTransitionedAt(500L)
        .setIssuedByStrategy("other")
        .setIssuedByStrategyScope(SCOPE)
        .setReplacedStorageOrdinal(66);
  }

  @SuppressWarnings("unchecked")
  private static TypedRecord<StorageOrdinalManagementRecord> command(
      final StorageOrdinalManagementRecord value) {
    final TypedRecord<StorageOrdinalManagementRecord> command = mock(TypedRecord.class);
    when(command.getValue()).thenReturn(value);
    return command;
  }
}
