/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.zeebe.engine.processing.hub.HubEventHandler;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSetTask.Phase;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSetTask.Received;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSetTask.Rejecting;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;

/**
 * Handles the policy change sets of Hub: checks whether the engine can apply a change set, and
 * starts a {@link PolicyChangeSetTask} for it, with the chunks of a policy update or with the
 * rejection. The task reports the change set once the engine finished it.
 *
 * <p>Each attempt at a change set gets a new update ID, so that the engine never takes the chunks
 * of an earlier attempt for this one. A task starts a new attempt through this handler if the
 * engine discarded the update of its attempt.
 */
@NullMarked
public final class PolicyChangeSetHandler implements HubEventHandler<PolicyChangeSetEvent> {

  private final PolicyChangeSetSplitter splitter;
  private final Supplier<String> updateIds;
  private final ChangeSetContext context;

  PolicyChangeSetHandler(
      final HubEventState hubEventState,
      final PolicyUpdateState policyUpdateState,
      final PolicyChangeSetSplitter splitter,
      final Supplier<String> updateIds) {
    this.splitter = splitter;
    this.updateIds = updateIds;
    context = new ChangeSetContext(hubEventState, policyUpdateState, this::attempt);
  }

  /** The handler that partition 1 uses, with chunks of the default size and random update IDs. */
  public static PolicyChangeSetHandler create(final ScheduledTaskState state) {
    return new PolicyChangeSetHandler(
        state.getHubEventState(),
        state.getPolicyUpdateState(),
        new PolicyChangeSetSplitter(PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET),
        () -> UUID.randomUUID().toString());
  }

  @Override
  public Task start(final PolicyChangeSetEvent event) {
    return new PolicyChangeSetTask(context, attempt(event));
  }

  /**
   * Starts an attempt at the change set: splits it into the chunks of an update with a new ID, or
   * rejects it if the engine cannot apply it.
   */
  private Phase attempt(final PolicyChangeSetEvent event) {
    final var updateId = updateIds.get();
    return splitter
        .split(event.payload(), event.sequence(), updateId)
        .fold(
            reason -> new Rejecting(event, updateId, reason),
            chunks -> new Received(event, chunks));
  }
}
