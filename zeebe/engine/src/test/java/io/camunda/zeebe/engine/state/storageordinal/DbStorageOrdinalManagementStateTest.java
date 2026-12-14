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
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalManagementState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class DbStorageOrdinalManagementStateTest {

  private static final String GLOBAL_SCOPE = "global";

  private MutableProcessingState processingState;
  private MutableStorageOrdinalManagementState state;

  @BeforeEach
  void setUp() {
    state = processingState.getStorageOrdinalManagementState();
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
        new StorageOrdinalRecord()
            .setStorageOrdinal(11)
            .setCreatedAt(1_000L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope(GLOBAL_SCOPE)
            .setClosedByStrategy("manual");

    // when
    state.createStorageOrdinal(record);

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> {
              assertThat(persisted.getStorageOrdinal()).isEqualTo(11);
              assertThat(persisted.getCreatedAt()).isEqualTo(1_000L);
              assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
              assertThat(persisted.getStatusTransitionedAt()).isEqualTo(2_000L);
              assertThat(persisted.getIssuedByStrategy()).isEqualTo("fixed");
              assertThat(persisted.getIssuedByStrategyScope()).isEqualTo(GLOBAL_SCOPE);
              assertThat(persisted.getClosedByStrategy()).isEqualTo("manual");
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
        .hasValueSatisfying(persisted -> assertThat(persisted.getCreatedAt()).isEqualTo(5_000L));
  }

  @Test
  void shouldReturnEmptyWhenScopeHasNoActiveStorageOrdinal() {
    // when
    final var result = state.getActiveStorageOrdinal(GLOBAL_SCOPE);

    // then
    assertThat(result).isEmpty();
  }

  @Test
  void shouldSetActiveStorageOrdinalForScope() {
    // when
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // then
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).hasValue(11);
  }

  @Test
  void shouldReplaceActiveStorageOrdinalOfTheSameScope() {
    // given
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // when
    state.setActiveStorageOrdinal(record(22, 2_000L, GLOBAL_SCOPE));

    // then
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).hasValue(22);
  }

  @Test
  void shouldKeepActiveStorageOrdinalsOfDifferentScopesApart() {
    // when
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.setActiveStorageOrdinal(record(22, 2_000L, "4"));

    // then
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).hasValue(11);
    assertThat(state.getActiveStorageOrdinal("4")).hasValue(22);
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
            PersistedStorageOrdinal::getStorageOrdinal,
            PersistedStorageOrdinal::getIssuedByStrategyScope)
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
    assertThat(result).extracting(PersistedStorageOrdinal::getStorageOrdinal).containsExactly(22);
  }

  @Test
  void shouldReturnCopiesOfActiveStorageOrdinals() {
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
    assertThat(result).hasSize(2);
    assertThat(result.get(0)).isNotSameAs(result.get(1));
    assertThat(result)
        .extracting(PersistedStorageOrdinal::getStorageOrdinal)
        .containsExactlyInAnyOrder(11, 22);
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
  void shouldCloseStorageOrdinal() {
    // given
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // when
    state.closeStorageOrdinal(closedRecord(11, 1_000L, 3_000L, StorageOrdinalStatus.CLOSED));

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> {
              assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
              assertThat(persisted.getCreatedAt()).isEqualTo(1_000L);
              assertThat(persisted.getIssuedByStrategy()).isEqualTo("fixed");
              assertThat(persisted.getIssuedByStrategyScope()).isEqualTo(GLOBAL_SCOPE);
              assertThat(persisted.getStatusTransitionedAt()).isEqualTo(3_000L);
            });
  }

  @Test
  void shouldForceClosedStatusWhenRecordHasAnotherStatus() {
    // given
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // when
    state.closeStorageOrdinal(closedRecord(11, 1_000L, 3_000L, StorageOrdinalStatus.ACTIVE));

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED));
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
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).isEmpty();
    assertThat(state.getActiveStorageOrdinals()).isEmpty();
  }

  @Test
  void shouldKeepActivePointerThatPointsToAnotherStorageOrdinal() {
    // given
    final var first = record(11, 1_000L, GLOBAL_SCOPE);
    final var second = record(22, 2_000L, GLOBAL_SCOPE);
    state.createStorageOrdinal(first);
    state.createStorageOrdinal(second);
    state.setActiveStorageOrdinal(first);
    state.setActiveStorageOrdinal(second);

    // when
    state.removeActiveStorageOrdinal(first);

    // then
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).hasValue(22);
  }

  @Test
  void shouldKeepActivePointerOfOtherScopes() {
    // given
    final var globalRecord = record(11, 1_000L, GLOBAL_SCOPE);
    final var partitionRecord = record(22, 2_000L, "4");
    state.createStorageOrdinal(globalRecord);
    state.setActiveStorageOrdinal(globalRecord);
    state.createStorageOrdinal(partitionRecord);
    state.setActiveStorageOrdinal(partitionRecord);

    // when
    state.removeActiveStorageOrdinal(globalRecord);

    // then
    assertThat(state.getActiveStorageOrdinal("4")).hasValue(22);
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).isEmpty();
  }

  @Test
  void shouldRemoveActivePointerOfEachScopeThatPointsToTheStorageOrdinal() {
    // given two scopes that point to the same storage ordinal, and one that points to another
    state.createStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.setActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));
    state.setActiveStorageOrdinal(record(11, 1_000L, "4"));
    final var other = record(22, 2_000L, "5");
    state.createStorageOrdinal(other);
    state.setActiveStorageOrdinal(other);

    // when
    state.removeActiveStorageOrdinal(record(11, 1_000L, GLOBAL_SCOPE));

    // then
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).isEmpty();
    assertThat(state.getActiveStorageOrdinal("4")).isEmpty();
    assertThat(state.getActiveStorageOrdinal("5")).hasValue(22);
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
    assertThat(state.getActiveStorageOrdinal(GLOBAL_SCOPE)).hasValue(22);
    assertThat(state.getActiveStorageOrdinals())
        .extracting(PersistedStorageOrdinal::getStorageOrdinal)
        .containsExactly(22);
  }

  @Test
  void shouldHaveNoManagementStorageOrdinalWhenNoneIsStored() {
    // when
    final var result = state.hasManagementStorageOrdinal();

    // then
    assertThat(result).isFalse();
  }

  @Test
  void shouldHaveManagementStorageOrdinalWhenOneIsStored() {
    // given
    state.createStorageOrdinal(record(11, 1000L, GLOBAL_SCOPE));

    // when
    final var result = state.hasManagementStorageOrdinal();

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldHaveManagementStorageOrdinalWhenTheOnlyOneIsClosed() {
    // given
    final var record = record(11, 1000L, GLOBAL_SCOPE);
    state.createStorageOrdinal(record);
    state.setActiveStorageOrdinal(record);
    state.closeStorageOrdinal(closedRecord(11, 1000L, 2000L, StorageOrdinalStatus.CLOSED));
    state.removeActiveStorageOrdinal(record);

    // when
    final var result = state.hasManagementStorageOrdinal();

    // then
    assertThat(result).isTrue();
  }

  private static StorageOrdinalRecord closedRecord(
      final int storageOrdinal,
      final long createdAt,
      final long transitionedAt,
      final StorageOrdinalStatus status) {
    return new StorageOrdinalRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(createdAt)
        .setStatus(status)
        .setTransitionedAt(transitionedAt)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope(GLOBAL_SCOPE);
  }

  private static StorageOrdinalRecord record(
      final int storageOrdinal, final long createdAt, final String scope) {
    return new StorageOrdinalRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(createdAt)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(createdAt)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope(scope);
  }
}
