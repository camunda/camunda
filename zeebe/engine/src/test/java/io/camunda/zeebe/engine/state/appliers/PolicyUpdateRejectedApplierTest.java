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

  private PolicyUpdateRejectedApplier applier;

  @BeforeEach
  void setup() {
    applier = new PolicyUpdateRejectedApplier(processingState.getHubEventState());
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
