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
final class StorageOrdinalManagementRolledOverApplierTest {

  private static final String GLOBAL_SCOPE = "global";

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableStorageOrdinalManagementState state;
  private StorageOrdinalManagementRolledOverV1Applier applier;

  @BeforeEach
  void setUp() {
    state = processingState.getStorageOrdinalManagementState();
    applier = new StorageOrdinalManagementRolledOverV1Applier(state);
  }

  @Test
  void shouldStoreStorageOrdinalAndSetItActive() {
    // given
    final var record = rolledOver(11, 1_000L);

    // when
    applier.applyState(1L, record);

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> {
              assertThat(persisted.getStorageOrdinal()).isEqualTo(11);
              assertThat(persisted.getCreatedAt()).isEqualTo(1_000L);
              assertThat(persisted.getIssuedByStrategyScope()).isEqualTo(GLOBAL_SCOPE);
            });
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(11);
  }

  @Test
  void shouldReplaceActiveStorageOrdinalOnNextRollover() {
    // given
    applier.applyState(1L, rolledOver(11, 1_000L));

    // when
    applier.applyState(2L, rolledOver(22, 2_000L));

    // then
    assertThat(state.getStorageOrdinal(11)).isPresent();
    assertThat(state.getStorageOrdinal(22)).isPresent();
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(22);
  }

  @Test
  void shouldOverwriteWhenTheSameOrdinalIsRolledOverAgain() {
    // given
    applier.applyState(1L, rolledOver(11, 1_000L));
    applier.applyState(2L, rolledOver(22, 2_000L));

    // when
    applier.applyState(3L, rolledOver(11, 3_000L));

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(11);
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(persisted -> assertThat(persisted.getCreatedAt()).isEqualTo(3_000L));
  }

  private static StorageOrdinalManagementRecord rolledOver(
      final int storageOrdinal, final long createdAt) {
    return new StorageOrdinalManagementRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(createdAt)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(createdAt)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope(GLOBAL_SCOPE);
  }
}
