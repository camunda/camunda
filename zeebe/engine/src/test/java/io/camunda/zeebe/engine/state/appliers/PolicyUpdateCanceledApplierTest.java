/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutablePolicyUpdateState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class PolicyUpdateCanceledApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutablePolicyUpdateState policyUpdateState;
  private PolicyUpdateCanceledApplier applier;

  @BeforeEach
  void setup() {
    policyUpdateState = processingState.getPolicyUpdateState();
    applier =
        new PolicyUpdateCanceledApplier(policyUpdateState, processingState.getHubEventState());
  }

  @Test
  void shouldRemoveTheCanceledUpdateAndItsChunks() {
    // given
    policyUpdateState.bufferChunk(1L, chunk(0, 2));

    // when
    applier.applyState(2L, chunk(0, 2).setErrorMessage("hangs after a leader change"));

    // then
    assertThat(policyUpdateState.getOpenUpdate()).isEmpty();
    assertThat(policyUpdateState.getChunk("update-1", 0)).isEmpty();
  }

  @Test
  void shouldRememberTheCanceledUpdateAsDiscarded() {
    // given
    policyUpdateState.bufferChunk(1L, chunk(0, 2));

    // when
    applier.applyState(2L, chunk(0, 2).setErrorMessage("hangs after a leader change"));

    // then the sender can tell that its own update was canceled, not an earlier attempt
    assertThat(policyUpdateState.getLastDiscardedUpdateId()).contains("update-1");
  }

  private static PolicyUpdateRecord chunk(final int chunkIndex, final int chunkCount) {
    return new PolicyUpdateRecord()
        .setPolicyId("policy-1")
        .setPolicyVersion(2L)
        .setBasePolicyVersion(1L)
        .setSeqNo(42L)
        .setUpdateId("update-1")
        .setChunkIndex(chunkIndex)
        .setChunkCount(chunkCount);
  }
}
