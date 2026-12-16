/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventType;
import io.camunda.zeebe.engine.state.mutable.MutablePolicyUpdateState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class PolicyUpdateRejectedApplierTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private MutablePolicyUpdateState policyUpdateState;
  private PolicyUpdateRejectedApplier applier;

  @BeforeEach
  void setup() {
    policyUpdateState = processingState.getPolicyUpdateState();
    applier =
        new PolicyUpdateRejectedApplier(policyUpdateState, processingState.getHubEventState());
  }

  @Test
  void shouldRemoveTheRejectedUpdateAndItsChunks() {
    // given an update whose identity command was rejected while it was applied
    final var chunk =
        new PolicyUpdateRecord()
            .setPolicyId("policy-1")
            .setPolicyVersion(2L)
            .setBasePolicyVersion(1L)
            .setSeqNo(42L)
            .setUpdateId("update-1")
            .setChunkIndex(0)
            .setChunkCount(1);
    policyUpdateState.bufferChunk(1L, chunk);

    // when
    applier.applyState(
        1L,
        new PolicyUpdateRecord()
            .setPolicyId("policy-1")
            .setSeqNo(42L)
            .setUpdateId("update-1")
            .setErrorMessage("group not found"));

    // then the next change set can be applied
    assertThat(policyUpdateState.getOpenUpdate()).isEmpty();
    assertThat(policyUpdateState.getChunk("update-1", 0)).isEmpty();
  }

  @Test
  void shouldFinishTheHubEventAsRejectedWithTheReason() {
    // given
    final var rejected =
        new PolicyUpdateRecord()
            .setPolicyId("policy-1")
            .setSeqNo(42L)
            .setUpdateId("update-1")
            .setErrorMessage("unknown entity type");

    // when
    applier.applyState(1L, rejected);

    // then the Hub sequence moves past the event, so it is never received again
    assertThat(processingState.getHubEventState().getLastFinished())
        .contains(
            new HubEvent(
                42L, HubEventType.POLICY_UPDATE, HubEventStatus.REJECTED, "unknown entity type"));
  }
}
