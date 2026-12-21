/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalPartitionState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class DbStorageOrdinalPartitionStateTest {

  private static final String GLOBAL_SCOPE = "global";

  private MutableProcessingState processingState;
  private MutableStorageOrdinalPartitionState state;

  @BeforeEach
  void setUp() {
    state = processingState.getStorageOrdinalPartitionState();
  }

  @Test
  void shouldReturnEmptyWhenStorageOrdinalIsNotStored() {
    // when
    final var result = state.getStorageOrdinal(11);

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldStoreStorageOrdinal() {
    // given
    final var record =
        new StorageOrdinalPartitionRecord()
            .setStorageOrdinal(11)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategyScope(GLOBAL_SCOPE);

    // when
    state.createStorageOrdinal(record);

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> {
              assertThat(persisted.getStorageOrdinal()).isEqualTo(11);
              assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
              assertThat(persisted.getTransitionedAt()).isEqualTo(2_000L);
              assertThat(persisted.getIssuedByStrategyScope()).isEqualTo(GLOBAL_SCOPE);
            });
  }

  @Test
  void shouldOverwriteStorageOrdinalWithTheSameOrdinal() {
    // given
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // when
    assertThatCode(() -> state.createStorageOrdinal(record(11, 5_000L, GLOBAL_SCOPE)))
        .doesNotThrowAnyException();

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getTransitionedAt()).isEqualTo(5_000L));
  }

  @Test
  void shouldReturnEmptyWhenScopeHasNoActiveStorageOrdinal() {
    // when
    final var result = state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE);

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldSetActiveStorageOrdinalForScope() {
    // when
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(11);
  }

  @Test
  void shouldReplaceActiveStorageOrdinalOfTheSameScope() {
    // given
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // when
    state.setActiveStorageOrdinal(record(22, 2_000L, GLOBAL_SCOPE));

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(22);
  }

  @Test
  void shouldKeepActiveStorageOrdinalsOfDifferentScopesApart() {
    // when
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.setActiveStorageOrdinal(record(22, 2_000L, "4"));

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(11);
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope("4")).hasValue(22);
  }

  @Test
  void shouldReturnCopyOfStoredStorageOrdinal() {
    // given
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.createStorageOrdinal(record(22, 2_000L, GLOBAL_SCOPE));

    // when
    final var first = state.getStorageOrdinal(11).orElseThrow();
    state.getStorageOrdinal(22).orElseThrow();

    // then
    assertThat(first.getStorageOrdinal()).isEqualTo(11);
  }

  @Test
  void shouldReturnNoActiveStorageOrdinalsWhenNoneIsSet() {
    // when
    final var result = state.getActiveStorageOrdinals();

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldReturnActiveStorageOrdinalOfEachScope() {
    // given
    final var globalRecord = record(11, 1_000L, GLOBAL_SCOPE);
    final var partitionRecord = record(22, 2_000L, "4");
    state.createStorageOrdinal(globalRecord);
    state.setActiveStorageOrdinal(globalRecord);
    state.createStorageOrdinal(partitionRecord);
    state.setActiveStorageOrdinal(partitionRecord);

    // when
    final var result = state.getActiveStorageOrdinals();

    // then
    assertThat(result)
        .extracting(
            PersistedPartitionStorageOrdinal::getStorageOrdinal,
            PersistedPartitionStorageOrdinal::getIssuedByStrategyScope)
        .containsExactlyInAnyOrder(tuple(11, GLOBAL_SCOPE), tuple(22, "4"));
  }

  @Test
  void shouldReturnOnlyTheLatestActiveStorageOrdinalOfAScope() {
    // given
    final var first = record(11, 1_000L, GLOBAL_SCOPE);
    final var second = record(22, 2_000L, GLOBAL_SCOPE);
    state.createStorageOrdinal(first);
    state.createStorageOrdinal(second);
    state.setActiveStorageOrdinal(first);
    state.setActiveStorageOrdinal(second);

    // when
    final var result = state.getActiveStorageOrdinals();

    // then
    assertThat(result)
        .extracting(PersistedPartitionStorageOrdinal::getStorageOrdinal)
        .containsExactly(22);
  }

  @Test
  void shouldSkipActivePointerWithoutStoredStorageOrdinal() {
    // given
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // when
    final var result = state.getActiveStorageOrdinals();

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldCloseStorageOrdinalWhateverTheStatusOfTheRecord() {
    // given
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.createStorageOrdinal(record(22, 2_000L, GLOBAL_SCOPE));

    // when
    state.closeStorageOrdinal(closedRecord(11, 3_000L, StorageOrdinalStatus.ACTIVE));

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> {
              assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
              assertThat(persisted.getIssuedByStrategyScope()).isEqualTo(GLOBAL_SCOPE);
              assertThat(persisted.getTransitionedAt()).isEqualTo(3_000L);
            });
    assertThat(state.getStorageOrdinal(22))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE));
  }

  @Test
  void shouldRemoveActivePointerOfClosedStorageOrdinal() {
    // given
    final var record = record(11, 1_000L, GLOBAL_SCOPE);
    state.createStorageOrdinal(record);
    state.setActiveStorageOrdinal(record);

    // when
    state.removeActiveStorageOrdinal(record);

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).isEmpty();
    assertThat(state.getActiveStorageOrdinals()).isEmpty();
  }

  @Test
  void shouldRemoveActivePointerOnlyOfTheScopeOfTheRecord() {
    // given two scopes that point to the same storage ordinal
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.setActiveStorageOrdinal(record(11, 1_000L, "4"));

    // when
    state.removeActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // then the pointer of the other scope stays, also if it points to the same storage ordinal
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).isEmpty();
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope("4")).hasValue(11);
  }

  @Test
  void shouldDoNothingWhenRemovedStorageOrdinalIsNotActive() {
    // given
    final var active = record(22, 2_000L, GLOBAL_SCOPE);
    state.createStorageOrdinal(active);
    state.setActiveStorageOrdinal(active);

    // when
    assertThatCode(() -> state.removeActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE)))
        .doesNotThrowAnyException();

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(22);
    assertThat(state.getActiveStorageOrdinals())
        .extracting(PersistedPartitionStorageOrdinal::getStorageOrdinal)
        .containsExactly(22);
  }

  private static StorageOrdinalPartitionRecord closedRecord(
      final int storageOrdinal, final long transitionedAt, final StorageOrdinalStatus status) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storageOrdinal)
        .setStatus(status)
        .setTransitionedAt(transitionedAt)
        .setIssuedByStrategyScope(GLOBAL_SCOPE);
  }

  private static StorageOrdinalPartitionRecord record(
      final int storageOrdinal, final long transitionedAt, final String scope) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storageOrdinal)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(transitionedAt)
        .setIssuedByStrategyScope(scope);
  }
}
