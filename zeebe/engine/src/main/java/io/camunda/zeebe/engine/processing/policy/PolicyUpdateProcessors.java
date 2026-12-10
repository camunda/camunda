/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior;
import io.camunda.zeebe.engine.processing.policy.hub.HubPolicyUpdateScheduler;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.immutable.ProcessingState;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.Objects;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public final class PolicyUpdateProcessors {

  private PolicyUpdateProcessors() {}

  /**
   * Creates the scheduler that reads the Hub feed, if this physical tenant is managed by Hub. Only
   * a hub-managed physical tenant reads the feed of Hub.
   */
  public static @Nullable HubPolicyUpdateScheduler createHubPolicyScheduler(
      final EngineConfiguration config,
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final FanoutFactory hubFanoutFactory) {
    if (!config.isHubManaged()) {
      return null;
    }
    return new HubPolicyUpdateScheduler(
        scheduledTaskStateFactory,
        hubFanoutFactory,
        Objects.requireNonNull(
            config.getHubTarget(), "Expected a Hub target for a hub-managed tenant"));
  }

  public static void addPolicyUpdateProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final ProcessingState processingState,
      final KeyGenerator keyGenerator,
      final Writers writers,
      final CommandDistributionBehavior distributionBehavior,
      final PolicyUpdateBehavior policyUpdateBehavior,
      final @Nullable HubPolicyUpdateScheduler hubPolicy) {
    final var policyUpdateState = processingState.getPolicyUpdateState();
    final var commandMapper = new PolicyUpdateCommandMapper(processingState);
    final var outcomeListener = policyUpdateBehavior.outcomeListener();
    typedRecordProcessors
        .onCommand(
            ValueType.POLICY_UPDATE,
            PolicyUpdateIntent.APPEND_CHUNK,
            new PolicyUpdateAppendChunkProcessor(
                policyUpdateState,
                processingState.getHubEventState(),
                keyGenerator,
                writers,
                outcomeListener))
        .onCommand(
            ValueType.POLICY_UPDATE,
            PolicyUpdateIntent.APPLY_CHUNK,
            new PolicyUpdateApplyChunkProcessor(
                policyUpdateState, policyUpdateBehavior, commandMapper, keyGenerator, writers))
        .onCommand(
            ValueType.POLICY_UPDATE,
            PolicyUpdateIntent.COMMIT_VERSION,
            new PolicyUpdateCommitVersionProcessor(
                policyUpdateBehavior, keyGenerator, distributionBehavior, writers, outcomeListener))
        .onCommand(
            ValueType.POLICY_UPDATE,
            PolicyUpdateIntent.CANCEL,
            new PolicyUpdateCancelProcessor(policyUpdateBehavior, keyGenerator, writers))
        .onCommand(
            ValueType.POLICY_UPDATE,
            PolicyUpdateIntent.REJECT,
            new PolicyUpdateRejectProcessor(
                policyUpdateState,
                processingState.getHubEventState(),
                keyGenerator,
                writers,
                outcomeListener));
    if (hubPolicy != null) {
      typedRecordProcessors.withListener(hubPolicy);
    }
  }
}
