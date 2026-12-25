/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessors;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;

/** Registers the reader of the Hub feed; only a hub-managed physical tenant reads it. */
@NullMarked
public final class HubProcessors {

  private HubProcessors() {}

  /**
   * @param scheduledTaskStateFactory the state that the cycles of the scheduler read
   * @param policyChangeSetHandlerFactory creates the handler of the policy change sets from that
   *     state
   * @param hubFanoutFactory opens the inbox of the feed
   */
  public static void addHubProcessors(
      final TypedRecordProcessors typedRecordProcessors,
      final Supplier<ScheduledTaskState> scheduledTaskStateFactory,
      final Function<ScheduledTaskState, HubEventHandler<PolicyChangeSetEvent>>
          policyChangeSetHandlerFactory,
      final FanoutFactory hubFanoutFactory,
      final EngineConfiguration config) {
    if (!config.isHubManaged()) {
      return;
    }
    typedRecordProcessors.withListener(
        new HubUpdateScheduler(
            scheduledTaskStateFactory,
            policyChangeSetHandlerFactory,
            hubFanoutFactory,
            Objects.requireNonNull(
                config.getHubTarget(), "Expected a Hub target for a hub-managed tenant")));
  }
}
