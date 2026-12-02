/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.api.ClusterBehaviorTracker;
import io.camunda.zeebe.clusterbehavior.tracker.impl.StubClusterBehaviorTracker;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.startup.StartupStep;
import io.camunda.zeebe.util.VersionUtil;

/**
 * Creates the broker's {@link ClusterBehaviorTracker}, which the partitions of every physical
 * tenant share. The supported set holds every capability in this binary's {@link
 * CapabilityCatalog}, with the binary's version as behavior version.
 *
 * <p>The step runs right after {@link ClusterServicesStep}, because the real tracker will learn
 * what the other brokers support from the cluster's members.
 */
public final class ClusterBehaviorTrackerStep implements StartupStep<BrokerStartupContext> {

  @Override
  public String getName() {
    return "Cluster Behavior Tracker";
  }

  @Override
  public ActorFuture<BrokerStartupContext> startup(
      final BrokerStartupContext brokerStartupContext) {
    final ActorFuture<BrokerStartupContext> started =
        brokerStartupContext.getConcurrencyControl().createFuture();

    final var supported =
        ClusterBehavior.of(
            VersionUtil.getSemanticVersion().orElse(ClusterBehavior.UNKNOWN_VERSION),
            CapabilityCatalog.values());
    brokerStartupContext.setClusterBehaviorTracker(new StubClusterBehaviorTracker(supported));

    started.complete(brokerStartupContext);
    return started;
  }

  @Override
  public ActorFuture<BrokerStartupContext> shutdown(
      final BrokerStartupContext brokerStartupContext) {
    final ActorFuture<BrokerStartupContext> stopped =
        brokerStartupContext.getConcurrencyControl().createFuture();

    brokerStartupContext.setClusterBehaviorTracker(null);

    stopped.complete(brokerStartupContext);
    return stopped;
  }
}
