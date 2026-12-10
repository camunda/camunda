/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.zeebe.engine.processing.policy.PolicyUpdateOutcomeListener;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyUpdateOutcome.Applied;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyUpdateOutcome.Failed;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyUpdateOutcome.Rejected;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;

/**
 * Keeps the outcomes of policy updates that are committed in the log, until the scheduler reports
 * them. The processors add them from post-commit tasks on the stream processor's actor; the
 * scheduler takes them on its own actor.
 *
 * <p>Only these outcomes are durable. The scheduler never takes an outcome from a state read,
 * because that state may hold records that are not committed in the log yet.
 */
@NullMarked
final class PolicyUpdateOutcomes implements PolicyUpdateOutcomeListener {

  /** Enough for the outcomes of the updates a previous leader left open, which nobody takes. */
  private static final int MAX_OUTCOMES = 16;

  private final Map<Long, PolicyUpdateOutcome> outcomes =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Entry<Long, PolicyUpdateOutcome> eldest) {
          return size() > MAX_OUTCOMES;
        }
      };

  @Override
  public void onCommitted(final String updateId, final long seqNo) {
    put(seqNo, new Applied());
  }

  @Override
  public void onFailed(final String updateId, final long seqNo, final String reason) {
    put(seqNo, new Failed(reason));
  }

  @Override
  public void onRejected(final String updateId, final long seqNo, final String reason) {
    put(seqNo, new Rejected(reason));
  }

  /**
   * Takes the outcome of the update for the Hub event with this sequence, if it is committed in the
   * log. The outcome is kept by sequence, not by update ID: every attempt at a change set gets a
   * new update ID, and the outcome of an earlier attempt, for example one a previous leader
   * started, is the outcome of the change set.
   */
  synchronized Optional<PolicyUpdateOutcome> take(final long seqNo) {
    return Optional.ofNullable(outcomes.remove(seqNo));
  }

  private synchronized void put(final long seqNo, final PolicyUpdateOutcome outcome) {
    outcomes.put(seqNo, outcome);
  }
}
