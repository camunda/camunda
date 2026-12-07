/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.atomix.primitive.partition.impl.DefaultPartitionManagementService;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Starts the {@link SystemPartition} when it is enabled. With the feature flag off, the step does
 * nothing and creates no directory.
 */
@NullMarked
final class SystemPartitionStep extends AbstractBrokerStartupStep {

  private @Nullable TopologyManagerImpl topologyManager;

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
    // the topology of the system partition group: every broker publishes the role of its replica
    // in it, so that a request finds the leader wherever it is
    final var topology =
        new TopologyManagerImpl(
            clusterServices.getMembershipService(),
            brokerStartupContext
                .getBrokerInfo()
                .withPartitionGroup(PartitionId.SYSTEM_PARTITION_GROUP));
    topologyManager = topology;
    final var systemPartition =
        SystemPartition.create(
            brokerCfg,
            brokerStartupContext.getMeterRegistry(),
            brokerStartupContext.getHealthCheckService(),
            topology);
    concurrencyControl.runOnCompletion(
        brokerStartupContext.getActorSchedulingService().submitActor(topology),
        (submitted, topologyError) -> {
          if (topologyError != null) {
            startupFuture.completeExceptionally(topologyError);
            return;
          }
          startSystemPartition(
              brokerStartupContext, systemPartition, concurrencyControl, startupFuture);
        });
  }

  private void startSystemPartition(
      final BrokerStartupContext brokerStartupContext,
      final SystemPartition systemPartition,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var clusterServices = brokerStartupContext.getClusterServices();
    concurrencyControl.runOnCompletion(
        systemPartition.start(
            brokerStartupContext.getActorSchedulingService(),
            new DefaultPartitionManagementService(
                clusterServices.getMembershipService(), clusterServices.getCommunicationService()),
            concurrencyControl),
        (ok, error) -> {
          if (error != null) {
            // a failed start does not run the shutdown of its step
            final var topology = topologyManager;
            topologyManager = null;
            if (topology != null) {
              topology.closeAsync();
            }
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
          final var topology = topologyManager;
          topologyManager = null;
          if (topology == null) {
            complete(shutdownFuture, brokerShutdownContext, error);
            return;
          }
          concurrencyControl.runOnCompletion(
              topology.closeAsync(),
              (closed, topologyError) ->
                  complete(
                      shutdownFuture,
                      brokerShutdownContext,
                      error != null ? error : topologyError));
        });
  }

  private static void complete(
      final ActorFuture<BrokerStartupContext> future,
      final BrokerStartupContext context,
      final @Nullable Throwable error) {
    if (error != null) {
      future.completeExceptionally(error);
    } else {
      future.complete(context);
    }
  }
}
