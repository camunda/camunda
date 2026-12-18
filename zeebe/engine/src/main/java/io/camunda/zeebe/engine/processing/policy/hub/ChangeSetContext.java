/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSetTask.Phase;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import java.util.Optional;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;

/**
 * What the phases of a {@link PolicyChangeSetTask} share: the state they read, how far the engine
 * handled a change set and whether an update is open or was discarded, and how they start a new
 * attempt.
 *
 * @param hubEventState how far the engine handled each change set, by its Hub sequence
 * @param policyUpdateState the open update, and the update the engine discarded last
 * @param newAttempt starts a new attempt at a change set, under a new update ID
 */
@NullMarked
record ChangeSetContext(
    HubEventState hubEventState,
    PolicyUpdateState policyUpdateState,
    Function<PolicyChangeSetEvent, Phase> newAttempt) {

  /** The Hub event of the sequence, if the engine received it and still stores it. */
  Optional<HubEvent> findHubEvent(final long seqNo) {
    return hubEventState
        .getLast()
        .filter(event -> event.seqNo() == seqNo)
        .or(() -> hubEventState.getLastFinished().filter(event -> event.seqNo() == seqNo));
  }

  /** The Hub event of the sequence, if the engine finished it. */
  Optional<HubEvent> findFinishedHubEvent(final long seqNo) {
    return findHubEvent(seqNo).filter(event -> event.status().isFinished());
  }

  /** Whether an update is open; the engine takes no other update until it ends. */
  boolean isUpdateOpen() {
    return policyUpdateState.getOpenUpdate().isPresent();
  }

  /** Whether the update is the one the engine discarded last, as it failed or was canceled. */
  boolean wasDiscardedInLastRun(final String updateId) {
    return policyUpdateState.getLastDiscardedUpdateId().filter(updateId::equals).isPresent();
  }
}
