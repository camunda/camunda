/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.camunda.zeebe.clusterbehavior.gossip.LocalViewGossip;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;

/**
 * Starts the broker's {@link LocalViewGossip}, which shares the local view of the broker's tracker
 * with the other members of the cluster, through the gossiper that the whole process shares, and
 * lets the view grow from the views that the other members share.
 *
 * <p>The step runs after {@link ClusterBehaviorTrackerStep}, since it needs the tracker, and after
 * {@link ClusterBehaviorCheckStep}, so that no view from another member reaches the tracker before
 * the check reads the view on disk. It also runs on a broker that the check refused, so that the
 * other members still learn its view. On shutdown, it stops the gossip before the tracker closes.
 * The view it published last stays visible to the other members until the broker leaves the
 * cluster.
 */
public final class LocalViewGossipStep extends AbstractBrokerStartupStep {

  // only accessed on the actor of the broker's startup process
  private LocalViewGossip gossip;

  @Override
  public String getName() {
    return "Local View Gossip";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext brokerStartupContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var localViewGossip =
        new LocalViewGossip(
            brokerStartupContext.getClusterGossiper(),
            brokerStartupContext.getClusterBehaviorTracker());

    concurrencyControl.runOnCompletion(
        brokerStartupContext.getActorSchedulingService().submitActor(localViewGossip),
        proceed(
            () -> {
              gossip = localViewGossip;
              startupFuture.complete(brokerStartupContext);
            },
            startupFuture));
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext brokerShutdownContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    final var localViewGossip = gossip;
    if (localViewGossip == null) {
      shutdownFuture.complete(brokerShutdownContext);
      return;
    }

    gossip = null;
    concurrencyControl.runOnCompletion(
        localViewGossip.closeAsync(),
        proceed(() -> shutdownFuture.complete(brokerShutdownContext), shutdownFuture));
  }
}
