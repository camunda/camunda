/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.atomix.primitive.partition.impl.DefaultPartitionManagementService;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import org.jspecify.annotations.NullMarked;

/**
 * Starts the {@link SystemPartition} when it is enabled. With the feature flag off, the step does
 * nothing and creates no directory.
 */
@NullMarked
final class SystemPartitionStep extends AbstractBrokerStartupStep {

  @Override
  public String getName() {
    return "System Partition";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext brokerStartupContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var brokerCfg = brokerStartupContext.getBrokerConfiguration();
    if (!brokerCfg.getCluster().getSystemPartition().isEnabled()) {
      startupFuture.complete(brokerStartupContext);
      return;
    }

    final var clusterServices = brokerStartupContext.getClusterServices();
    final var systemPartition =
        SystemPartition.create(
            brokerCfg,
            brokerStartupContext.getMeterRegistry(),
            brokerStartupContext.getHealthCheckService());
    concurrencyControl.runOnCompletion(
        systemPartition.start(
            brokerStartupContext.getActorSchedulingService(),
            new DefaultPartitionManagementService(
                clusterServices.getMembershipService(), clusterServices.getCommunicationService()),
            concurrencyControl),
        (ok, error) -> {
          if (error != null) {
            startupFuture.completeExceptionally(error);
            return;
          }

          brokerStartupContext.setSystemPartition(systemPartition);
          startupFuture.complete(brokerStartupContext);
        });
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext brokerShutdownContext,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    final var systemPartition = brokerShutdownContext.getSystemPartition();
    if (systemPartition == null) {
      shutdownFuture.complete(brokerShutdownContext);
      return;
    }

    concurrencyControl.runOnCompletion(
        systemPartition.stop(concurrencyControl),
        (ok, error) -> {
          brokerShutdownContext.setSystemPartition(null);
          if (error != null) {
            shutdownFuture.completeExceptionally(error);
          } else {
            shutdownFuture.complete(brokerShutdownContext);
          }
        });
  }
}
