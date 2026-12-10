/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventType;
import io.camunda.zeebe.engine.state.mutable.MutableHubEventState;
import io.camunda.zeebe.engine.state.mutable.MutablePolicyUpdateState;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import org.jspecify.annotations.NullMarked;

/**
 * Finishes a Hub change set whose content cannot be applied as {@code REJECTED}, so the Hub
 * sequence moves past it. If the change set was rejected while it was applied, its update and the
 * buffered chunks are removed, so the next change set can be applied.
 */
@NullMarked
public final class PolicyUpdateRejectedApplier
    implements TypedEventApplier<PolicyUpdateIntent, PolicyUpdateRecord> {

  private final MutablePolicyUpdateState policyUpdateState;
  private final MutableHubEventState hubEventState;

  public PolicyUpdateRejectedApplier(
      final MutablePolicyUpdateState policyUpdateState, final MutableHubEventState hubEventState) {
    this.policyUpdateState = policyUpdateState;
    this.hubEventState = hubEventState;
  }

  @Override
  public void applyState(final long key, final PolicyUpdateRecord value) {
    policyUpdateState.removeAll();
    hubEventState.setStatus(
        value.getSeqNo(),
        HubEventType.POLICY_UPDATE,
        HubEventStatus.REJECTED,
        value.getErrorMessage());
  }
}
