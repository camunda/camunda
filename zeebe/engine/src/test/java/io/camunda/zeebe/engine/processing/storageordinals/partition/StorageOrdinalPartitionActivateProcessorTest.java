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
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

final class StorageOrdinalPartitionActivateProcessorTest {

  private static final long KEY = 42L;
  private static final int PARTITION_ID = 3;
  private static final String SCOPE = "global";
  private static final String OTHER_SCOPE = "key:42";

  private final StorageOrdinalPartitionState partitionState =
      mock(StorageOrdinalPartitionState.class);
  private final StateWriter stateWriter = mock(StateWriter.class);
  private final TypedRejectionWriter rejectionWriter = mock(TypedRejectionWriter.class);

  private StorageOrdinalPartitionActivateProcessor processor;

  @BeforeEach
  void setUp() {
    final var writers = mock(Writers.class);
    when(writers.state()).thenReturn(stateWriter);
    when(writers.rejection()).thenReturn(rejectionWriter);

    processor =
        new StorageOrdinalPartitionActivateProcessor(
            new StorageOrdinalPartitionBehaviours(partitionState, PARTITION_ID), writers);
  }

  @Test
  void shouldActivateStorageOrdinal() {
    // given a command with a status and a partition id that are not those of the event
    final var value = activate(22).setStatus(StorageOrdinalStatus.PENDING).setPartitionId(9);

    // when
    processor.processRecord(command(value));

    // then
    final var activated = verifyOnlyActivated();
    assertThat(activated.getStorageOrdinal()).isEqualTo(22);
    assertThat(activated.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(activated.getTransitionedAt()).isEqualTo(1000L);
    assertThat(activated.getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(activated.getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(activated.getReplacedStorageOrdinal()).isEqualTo(-1);
  }

  @Test
  void shouldNotChangeTheCommandValue() {
    // given
    final var value = activate(22).setStatus(StorageOrdinalStatus.PENDING).setPartitionId(9);

    // when
    processor.processRecord(command(value));

    // then
    assertThat(value.getStatus()).isEqualTo(StorageOrdinalStatus.PENDING);
    assertThat(value.getPartitionId()).isEqualTo(9);
  }

  @Test
  void shouldActivateLowestStorageOrdinal() {
    // when the lowest storage ordinal that the management issues is activated
    processor.processRecord(command(activate(1)));

    // then
    assertThat(verifyOnlyActivated().getStorageOrdinal()).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0})
  void shouldRejectActivateOfStorageOrdinalThatIsNotGreaterThanZero(final int storageOrdinal) {
    // given
    final var command = command(activate(storageOrdinal));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command,
        RejectionType.INVALID_ARGUMENT,
        "Expected the new storage ordinal to be greater than 0, but it is " + storageOrdinal);
  }

  @Test
  void shouldRejectActivateWhenStorageOrdinalIsActiveInItsScope() {
    // given the storage ordinal is active already, for example from an earlier command
    givenActive(22, SCOPE);
    final var command = command(activate(22));

    // when the same command comes again
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be none, but it is 22");
  }

  @Test
  void shouldCloseStorageOrdinalOnlyOnceWhenItReplacesItself() {
    // given
    givenActive(22, SCOPE);

    // when
    processor.processRecord(command(activate(22).setReplacedStorageOrdinal(22)));

    // then it is closed as the replaced one, and not a second time as one of another scope
    final var inOrder = inOrder(stateWriter);
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), any(RecordValue.class));
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.ACTIVATED), any(RecordValue.class));
    verifyNoMoreInteractions(stateWriter);
  }

  @Test
  void shouldCloseStorageOrdinalInAnotherScopeBeforeItIsActivated() {
    // given
    givenActive(22, OTHER_SCOPE);

    // when
    processor.processRecord(command(activate(22)));

    // then
    final var closed = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    final var activated = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    final var inOrder = inOrder(stateWriter);
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), closed.capture());
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.ACTIVATED), activated.capture());
    verifyNoMoreInteractions(stateWriter);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());

    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(22);
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(OTHER_SCOPE);
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getTransitionedAt()).isEqualTo(1000L);
    assertThat(closed.getValue().getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(activated.getValue().getStorageOrdinal()).isEqualTo(22);
    assertThat(activated.getValue().getIssuedByStrategyScope()).isEqualTo(SCOPE);
  }

  @Test
  void shouldCloseReplacedStorageOrdinalBeforeTheActivation() {
    // given
    givenActive(11, SCOPE);
    final var value = activate(22).setReplacedStorageOrdinal(11);

    // when
    processor.processRecord(command(value));

    // then the events have one key, and the close comes before the activation
    final var closed = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    final var activated = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    final var inOrder = inOrder(stateWriter);
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), closed.capture());
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.ACTIVATED), activated.capture());
    verifyNoMoreInteractions(stateWriter);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());

    // and the close has the stored values, and the time of the command
    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(closed.getValue().getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(closed.getValue().getTransitionedAt()).isEqualTo(1000L);
    assertThat(closed.getValue().getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(closed.getValue().getReplacedStorageOrdinal()).isEqualTo(-1);

    assertThat(activated.getValue().getStorageOrdinal()).isEqualTo(22);
    assertThat(activated.getValue().getReplacedStorageOrdinal()).isEqualTo(11);
  }

  @Test
  void shouldCloseReplacedStorageOrdinalBeforeTheNewOneOfAnotherScope() {
    // given the active storage ordinal of the scope, and the new one active in another scope
    givenActive(11, SCOPE);
    givenActive(22, OTHER_SCOPE);
    final var value = activate(22).setReplacedStorageOrdinal(11);

    // when
    processor.processRecord(command(value));

    // then
    final var closed = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    final var inOrder = inOrder(stateWriter);
    inOrder
        .verify(stateWriter, times(2))
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), closed.capture());
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.ACTIVATED), any(RecordValue.class));
    verifyNoMoreInteractions(stateWriter);

    assertThat(closed.getAllValues().get(0).getStorageOrdinal()).isEqualTo(11);
    assertThat(closed.getAllValues().get(0).getIssuedByStrategyScope()).isEqualTo(SCOPE);
    assertThat(closed.getAllValues().get(1).getStorageOrdinal()).isEqualTo(22);
    assertThat(closed.getAllValues().get(1).getIssuedByStrategyScope()).isEqualTo(OTHER_SCOPE);
  }

  @Test
  void shouldActivateWhenScopeHasNoActiveStorageOrdinalToReplace() {
    // given the replaced storage ordinal is active only in another scope
    givenActive(11, OTHER_SCOPE);
    final var value = activate(22).setReplacedStorageOrdinal(11);

    // when
    processor.processRecord(command(value));

    // then the partition activates the new one and does not close the one of the other scope
    final var activated = verifyOnlyActivated();
    assertThat(activated.getStorageOrdinal()).isEqualTo(22);
    assertThat(activated.getReplacedStorageOrdinal()).isEqualTo(11);
  }

  @Test
  void shouldActivateWhenPartitionDoesNotHaveTheReplacedStorageOrdinal() {
    // given a partition without a storage ordinal, for example one that was added later

    // when
    processor.processRecord(command(activate(22).setReplacedStorageOrdinal(11)));

    // then
    final var activated = verifyOnlyActivated();
    assertThat(activated.getStorageOrdinal()).isEqualTo(22);
    assertThat(activated.getReplacedStorageOrdinal()).isEqualTo(11);
  }

  @Test
  void shouldRejectActivateWhenScopeHasAnotherActiveStorageOrdinalThanTheReplacedOne() {
    // given
    givenActive(33, SCOPE);
    final var command = command(activate(22).setReplacedStorageOrdinal(11));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be 11, but it is 33");
  }

  @Test
  void shouldRejectActivateWhenScopeHasAnActiveStorageOrdinalAndTheCommandReplacesNone() {
    // given
    givenActive(33, SCOPE);
    final var command = command(activate(22));

    // when
    processor.processRecord(command);

    // then
    verifyRejection(
        command, "Expected the active storage ordinal of scope 'global' to be none, but it is 33");
  }

  @Test
  void shouldActivateWithoutCloseWhenReplacedStorageOrdinalIsClosedAlready() {
    // given a damaged state: a closed storage ordinal that the active pointer of the scope still
    // points to
    givenStored(11, StorageOrdinalStatus.CLOSED, SCOPE);
    when(partitionState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));

    // when
    processor.processRecord(command(activate(22).setReplacedStorageOrdinal(11)));

    // then the partition follows the management partition, and writes no second close
    assertThat(verifyOnlyActivated().getStorageOrdinal()).isEqualTo(22);
  }

  @Test
  void shouldActivateWithoutCloseWhenReplacedStorageOrdinalIsNotInTheState() {
    // given a damaged state: an active pointer of the scope to a storage ordinal that the state
    // does not have
    when(partitionState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));

    // when
    processor.processRecord(command(activate(22).setReplacedStorageOrdinal(11)));

    // then
    assertThat(verifyOnlyActivated().getStorageOrdinal()).isEqualTo(22);
  }

  @Test
  void shouldActivateStorageOrdinalAgainAfterItWasClosedInAnotherScope() {
    // given a closed storage ordinal of another scope, which is not active in a scope
    givenStored(22, StorageOrdinalStatus.CLOSED, OTHER_SCOPE);

    // when
    processor.processRecord(command(activate(22)));

    // then it is not closed again
    assertThat(verifyOnlyActivated().getStorageOrdinal()).isEqualTo(22);
  }

  @Test
  void shouldActivateStorageOrdinalAgainAfterItWasClosedInItsScope() {
    // given a closed storage ordinal of the scope, and no active one
    givenStored(22, StorageOrdinalStatus.CLOSED, SCOPE);

    // when
    processor.processRecord(command(activate(22)));

    // then it is not closed again
    assertThat(verifyOnlyActivated().getStorageOrdinal()).isEqualTo(22);
  }

  @Test
  void shouldCloseStorageOrdinalOfAnotherScopeWhenReplacedStorageOrdinalIsNotInTheState() {
    // given a damaged state for the replaced storage ordinal, and the new one active in another
    // scope
    when(partitionState.maybeActiveStorageOrdinalByStrategyScope(SCOPE))
        .thenReturn(OptionalInt.of(11));
    givenActive(22, OTHER_SCOPE);

    // when
    processor.processRecord(command(activate(22).setReplacedStorageOrdinal(11)));

    // then only the storage ordinal of the other scope is closed
    final var closed = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    final var inOrder = inOrder(stateWriter);
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(eq(KEY), eq(StorageOrdinalPartitionIntent.CLOSED), closed.capture());
    inOrder
        .verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.ACTIVATED), any(RecordValue.class));
    verifyNoMoreInteractions(stateWriter);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());

    assertThat(closed.getValue().getStorageOrdinal()).isEqualTo(22);
    assertThat(closed.getValue().getIssuedByStrategyScope()).isEqualTo(OTHER_SCOPE);
  }

  private StorageOrdinalPartitionRecord verifyOnlyActivated() {
    final var activated = ArgumentCaptor.forClass(StorageOrdinalPartitionRecord.class);
    verify(stateWriter)
        .appendFollowUpEvent(
            eq(KEY), eq(StorageOrdinalPartitionIntent.ACTIVATED), activated.capture());
    verifyNoMoreInteractions(stateWriter);
    verify(rejectionWriter, never()).appendRejection(any(), any(), any());
    return activated.getValue();
  }

  private static StorageOrdinalPartitionRecord activate(final int storageOrdinal) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storageOrdinal)
        .setStatus(StorageOrdinalStatus.ACTIVE)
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
