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
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Starts the broker's {@link ClusterBehaviorTracker}, which the partitions of every physical tenant
 * share. The supported set holds every capability in this binary's {@link CapabilityCatalog}, with
 * the binary's version as behavior version.
 *
 * <p>The tracker is a {@link LocalViewTracker}. It keeps the broker's view of the enabled
 * capabilities in a {@link LocalViewFile} in the broker's data directory, next to the cluster
 * topology file, so that the view survives a restart. The step creates the data directory if it is
 * missing, so that the tracker can write the file as soon as it receives a greater set.
 *
 * <p>The step runs right after {@link ClusterServicesStep}, because the tracker will learn the
 * enabled set from the cluster's members.
 */
public final class ClusterBehaviorTrackerStep extends AbstractBrokerStartupStep {

  // only accessed on the actor of the broker's startup process
  private LocalViewTracker tracker;

  @Override
  public String getName() {
    return "Cluster Behavior Tracker";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext brokerStartupContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var dataDirectory =
        Path.of(brokerStartupContext.getBrokerConfiguration().getData().getDirectory());
    try {
      FileUtil.ensureDirectoryExists(dataDirectory);
    } catch (final IOException e) {
      startupFuture.completeExceptionally(e);
      return;
    }

    final var supported =
        ClusterBehavior.of(
            VersionUtil.getSemanticVersion().orElse(ClusterBehavior.UNKNOWN_VERSION),
            CapabilityCatalog.values());
    final var localViewTracker = new LocalViewTracker(supported, new LocalViewFile(dataDirectory));

    concurrencyControl.runOnCompletion(
        brokerStartupContext
            .getActorSchedulingService()
            .submitActor(localViewTracker, SchedulingHints.ioBound()),
        proceed(
            () -> {
              tracker = localViewTracker;
              brokerStartupContext.setClusterBehaviorTracker(localViewTracker);
              startupFuture.complete(brokerStartupContext);
            },
            startupFuture));
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext brokerShutdownContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    brokerShutdownContext.setClusterBehaviorTracker(null);

    final var localViewTracker = tracker;
    if (localViewTracker == null) {
      shutdownFuture.complete(brokerShutdownContext);
      return;
    }

    tracker = null;
    concurrencyControl.runOnCompletion(
        localViewTracker.closeAsync(),
        proceed(() -> shutdownFuture.complete(brokerShutdownContext), shutdownFuture));
  }
}
