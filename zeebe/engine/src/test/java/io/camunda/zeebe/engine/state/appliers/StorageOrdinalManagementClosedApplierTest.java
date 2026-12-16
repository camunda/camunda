/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalManagementState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class StorageOrdinalManagementClosedApplierTest {

  private static final String GLOBAL_SCOPE = "global";

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableStorageOrdinalManagementState state;
  private StorageOrdinalManagementClosedV1Applier applier;

  @BeforeEach
  void setUp() {
    state = processingState.getStorageOrdinalManagementState();
    applier = new StorageOrdinalManagementClosedV1Applier(state);
  }

  @Test
  void shouldCloseStorageOrdinalAndRemoveItsActivePointer() {
    // given
    final var active = record(11, 1_000L, StorageOrdinalStatus.ACTIVE);
    state.createStorageOrdinal(active);
    state.setActiveStorageOrdinal(active);

    // when
    applier.applyState(1L, record(11, 2_000L, StorageOrdinalStatus.CLOSED));

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED));
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).isEmpty();
  }

  @Test
  void shouldKeepNewerActiveStorageOrdinalOfTheScope() {
    // given
    final var first = record(11, 1_000L, StorageOrdinalStatus.ACTIVE);
    final var second = record(22, 2_000L, StorageOrdinalStatus.ACTIVE);
    state.createStorageOrdinal(first);
    state.setActiveStorageOrdinal(first);
    state.createStorageOrdinal(second);
    state.setActiveStorageOrdinal(second);

    // when
    applier.applyState(1L, record(11, 3_000L, StorageOrdinalStatus.CLOSED));

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED));
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(22);
    assertThat(state.getStorageOrdinal(22))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE));
  }

  private static StorageOrdinalManagementRecord record(
      final int storageOrdinal, final long transitionedAt, final StorageOrdinalStatus status) {
    return new StorageOrdinalManagementRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(1_000L)
        .setStatus(status)
        .setTransitionedAt(transitionedAt)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope(GLOBAL_SCOPE);
  }
}
