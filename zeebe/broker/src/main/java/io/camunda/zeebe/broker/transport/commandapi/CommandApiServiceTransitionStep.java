/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.commandapi;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.PartitionTransitionStep;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import org.jspecify.annotations.Nullable;

public class CommandApiServiceTransitionStep implements PartitionTransitionStep {
  private @Nullable ActorFuture<Void> pendingPrepare;

  @Override
  public void onNewRaftRole(final PartitionTransitionContext context, final Role newRole) {
    // Run immediately rather than waiting for prepareTransition so CommandApiRequestHandler stops
    // returning RESOURCE_EXHAUSTED as soon as Raft changes role, even if prepareTransition stalls
    // behind paused actors. Keep the future so prepareTransition still awaits completion.
    pendingPrepare =
        switch (newRole) {
          case LEADER -> null;
          case INACTIVE ->
              context.getCommandApiService().unregisterHandlers(context.getPartitionId());
          default -> context.getCommandApiService().deactivateHandlers(context.getPartitionId());
        };
  }

  @Override
  public ActorFuture<Void> prepareTransition(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    final var pending = pendingPrepare;
    pendingPrepare = null;
    if (pending != null) {
      return pending;
    }
    return context.getConcurrencyControl().createCompletedFuture();
  }

  @Override
  public ActorFuture<Void> transitionTo(
      final PartitionTransitionContext context, final long term, final Role targetRole) {
    return switch (targetRole) {
      case LEADER ->
          context
              .getCommandApiService()
              .registerHandlers(
                  context.getPartitionId(), context.getLogStream(), context.getQueryService());
      default -> context.getConcurrencyControl().createCompletedFuture();
    };
  }

  @Override
  public String getName() {
    return "CommandApiService";
  }
}
