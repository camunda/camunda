/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.regioncontroller.RegionController;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Starts the {@link RegionController}, which runs the zone loss detector while this broker leads
 * the system partition, as only its leader decides on the loss of a zone. The step does nothing
 * unless the region controller is enabled.
 */
@NullMarked
final class RegionControllerStep extends AbstractBrokerStartupStep {

  private @Nullable RegionController controller;

  @Override
  public String getName() {
    return "Region Controller";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext brokerStartupContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var enabled =
        brokerStartupContext.getBrokerConfiguration().getCluster().getFailover().isEnabled();
    if (!enabled) {
      startupFuture.complete(brokerStartupContext);
      return;
    }

    final var newController =
        new RegionController(
            brokerStartupContext.getClusterServices().getMembershipService(),
            controlZones(brokerStartupContext));
    concurrencyControl.runOnCompletion(
        brokerStartupContext.getActorSchedulingService().submitActor(newController),
        (ok, error) -> {
          if (error != null) {
            startupFuture.completeExceptionally(error);
            return;
          }
          controller = newController;
          brokerStartupContext.setRegionController(newController);
          brokerStartupContext.getClusterConfigurationService().addUpdateListener(newController);
          requireNonNull(brokerStartupContext.getSystemPartition())
              .raftPartition()
              .addRoleChangeListener(newController);
          startupFuture.complete(brokerStartupContext);
        });
  }

  private static Set<String> controlZones(final BrokerStartupContext context) {
    return context
        .getBrokerConfiguration()
        .getExperimental()
        .getPartitioning()
        .getZoneAware()
        .zones()
        .stream()
        .filter(ZoneCfg::isControl)
        .map(ZoneCfg::name)
        .collect(Collectors.toUnmodifiableSet());
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext brokerShutdownContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    final var runningController = controller;
    if (runningController == null) {
      shutdownFuture.complete(brokerShutdownContext);
      return;
    }

    requireNonNull(brokerShutdownContext.getSystemPartition())
        .raftPartition()
        .removeRoleChangeListener(runningController);
    brokerShutdownContext.getClusterConfigurationService().removeUpdateListener(runningController);
    concurrencyControl.runOnCompletion(
        runningController.closeAsync(),
        (ok, error) -> {
          controller = null;
          brokerShutdownContext.setRegionController(null);
          if (error != null) {
            shutdownFuture.completeExceptionally(error);
          } else {
            shutdownFuture.complete(brokerShutdownContext);
          }
        });
  }
}
