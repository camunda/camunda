/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.slf4j.Logger;

/**
 * Checks that the binary of this broker supports every capability of the broker's local view, so
 * every capability that the cluster has enabled, as far as the broker knows. If the binary misses
 * one, the step logs an error and refuses the broker in its {@link BrokerHealthCheckService}. The
 * {@link BrokerStartupProcess} then starts none of the services that read or write the data of the
 * broker: the broker stays in the cluster, shares its view, and reports that it is not ready.
 *
 * <p>The step runs after {@link ClusterBehaviorTrackerStep}, which reads the view from disk, and
 * before {@link LocalViewGossipStep}, which lets views from the other members reach the tracker. So
 * the check uses only the view on disk, and never waits for the other members. A view that can't be
 * read counts as empty, so the check passes.
 *
 * <p>The check compares the capabilities only, with {@link ClusterBehavior#isSuperset}: a binary
 * whose behavior version is lower than the view's still passes if it supports every capability.
 */
public final class ClusterBehaviorCheckStep extends AbstractBrokerStartupStep {

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;
  private static final int MAX_LOGGED_CAPABILITIES = 20;

  @Override
  public String getName() {
    return "Cluster Behavior Check";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext brokerStartupContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var tracker = brokerStartupContext.getClusterBehaviorTracker();
    concurrencyControl.runOnCompletion(
        tracker.started(),
        proceed(
            () -> {
              if (!supportsTheView(tracker)) {
                brokerStartupContext.getHealthCheckService().refuse();
              }
              startupFuture.complete(brokerStartupContext);
            },
            startupFuture));
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext brokerShutdownContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    shutdownFuture.complete(brokerShutdownContext);
  }

  private static boolean supportsTheView(final ClusterBehaviorTracker tracker) {
    final var supported = tracker.supported();
    final var view = tracker.enabled();
    if (ClusterBehavior.isSuperset(supported, view)) {
      return true;
    }

    LOG.error(
        "Expected the binary of this broker to support every capability that the cluster has"
            + " enabled, but it misses the capabilities {}. The local view of the broker has the"
            + " behavior version {}, and the binary {}. The broker stays in the cluster, but starts"
            + " none of its partitions, and reports that it is not ready. Start it with a binary"
            + " that supports these capabilities.",
        describe(ClusterBehavior.missing(supported, view, MAX_LOGGED_CAPABILITIES + 1)),
        view.behaviorVersion(),
        supported.behaviorVersion());
    return false;
  }

  private static String describe(final int[] missing) {
    final var listed =
        Arrays.stream(missing)
            .limit(MAX_LOGGED_CAPABILITIES)
            .mapToObj(String::valueOf)
            .collect(Collectors.joining(", "));
    return missing.length > MAX_LOGGED_CAPABILITIES ? "[" + listed + ", ...]" : "[" + listed + "]";
  }
}
