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
import io.camunda.zeebe.engine.state.mutable.MutableStorageOrdinalPartitionState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class StorageOrdinalPartitionActivatedApplierTest {

  private static final String GLOBAL_SCOPE = "global";

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutableStorageOrdinalPartitionState state;
  private StorageOrdinalPartitionActivatedV1Applier applier;

  @BeforeEach
  void setUp() {
    state = processingState.getStorageOrdinalPartitionState();
    applier = new StorageOrdinalPartitionActivatedV1Applier(state);
  }

  @Test
  void shouldStoreStorageOrdinalAndSetItActive() {
    // given
    final var record = activated(11, 1_000L);

    // when
    applier.applyState(1L, record);

    // then
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> {
              assertThat(persisted.getStorageOrdinal()).isEqualTo(11);
              assertThat(persisted.getTransitionedAt()).isEqualTo(1_000L);
              assertThat(persisted.getIssuedByStrategyScope()).isEqualTo(GLOBAL_SCOPE);
            });
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(11);
  }

  @Test
  void shouldReplaceActiveStorageOrdinalOnNextActivation() {
    // given
    applier.applyState(1L, activated(11, 1_000L));

    // when
    applier.applyState(2L, activated(22, 2_000L));

    // then
    assertThat(state.getStorageOrdinal(11)).isPresent();
    assertThat(state.getStorageOrdinal(22)).isPresent();
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(22);
  }

  @Test
  void shouldOverwriteWhenTheSameOrdinalIsActivatedAgain() {
    // given
    applier.applyState(1L, activated(11, 1_000L));
    applier.applyState(2L, activated(22, 2_000L));

    // when
    applier.applyState(3L, activated(11, 3_000L));

    // then
    assertThat(state.maybeActiveStorageOrdinalByStrategyScope(GLOBAL_SCOPE)).hasValue(11);
    assertThat(state.getStorageOrdinal(11))
        .hasValueSatisfying(
            persisted -> assertThat(persisted.getTransitionedAt()).isEqualTo(3_000L));
  }

  private static StorageOrdinalPartitionRecord activated(
      final int storageOrdinal, final long transitionedAt) {
    return new StorageOrdinalPartitionRecord()
        .setStorageOrdinal(storageOrdinal)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(transitionedAt)
        .setIssuedByStrategyScope(GLOBAL_SCOPE);
  }
}
