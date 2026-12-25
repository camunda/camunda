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
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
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
            failStart(startupFuture, error);
            return;
          }

          brokerStartupContext.setSystemPartition(systemPartition);
          startMetaStore(brokerStartupContext, systemPartition, concurrencyControl, startupFuture);
        });
  }

  /**
   * Starts the store on the replica without waiting for it to be ready or to catch up: nothing that
   * starts after this step, the data partitions included, waits for the system partition, and a
   * consumer of the store refreshes its view once the replica has the log. A log that the store
   * cannot apply does not fail the start either: the store reports it in the health of the system
   * partition.
   */
  private void startMetaStore(
      final BrokerStartupContext brokerStartupContext,
      final SystemPartition systemPartition,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    final var brokerTopology = brokerStartupContext.getBrokerClient().getTopologyManager();
    concurrencyControl.runOnCompletion(
        SystemPartitionMetaStore.start(
            systemPartition,
            brokerStartupContext.getActorSchedulingService(),
            brokerStartupContext.getClusterServices().getCommunicationService(),
            () -> {
              final var leader =
                  brokerTopology
                      .getTopology(PartitionId.SYSTEM_PARTITION_GROUP)
                      .getLeaderForPartition(SystemPartition.PARTITION_ID.number());
              return leader == null ? null : leader.memberId();
            },
            brokerStartupContext
                .getBrokerConfiguration()
                .getExperimental()
                .getRaft()
                .getRequestTimeout(),
            concurrencyControl),
        (metaStore, error) -> {
          if (error != null) {
            // a failed start does not run the shutdown of its step
            concurrencyControl.runOnCompletion(
                systemPartition.stop(concurrencyControl),
                (stopped, stopError) -> {
                  brokerStartupContext.setSystemPartition(null);
                  failStart(startupFuture, error);
                });
            return;
          }
          systemPartition.registerHealthComponent(metaStore.health());
          brokerStartupContext.setMetaStore(metaStore);
          startupFuture.complete(brokerStartupContext);
        });
  }

  /** A failed start does not run the shutdown of its step, so it closes the topology itself. */
  private void failStart(
      final ActorFuture<BrokerStartupContext> startupFuture, final Throwable error) {
    final var topology = topologyManager;
    topologyManager = null;
    if (topology != null) {
      topology.closeAsync();
    }
    startupFuture.completeExceptionally(error);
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

    // the store first: its subscriptions close before the replica they read from is gone
    final var metaStore = brokerShutdownContext.getMetaStore();
    brokerShutdownContext.setMetaStore(null);
    if (metaStore != null) {
      // out of the health before it closes, so that a closed store is not reported as dead
      systemPartition.removeHealthComponent(metaStore.health());
    }
    final var storeStopped =
        metaStore == null ? CompletableActorFuture.completed() : metaStore.stop(concurrencyControl);
    concurrencyControl.runOnCompletion(
        storeStopped,
        (storeOk, storeError) ->
            stopSystemPartition(
                brokerShutdownContext,
                systemPartition,
                concurrencyControl,
                shutdownFuture,
                storeError));
  }

  private void stopSystemPartition(
      final BrokerStartupContext brokerShutdownContext,
      final SystemPartition systemPartition,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture,
      final @Nullable Throwable storeError) {
    concurrencyControl.runOnCompletion(
        systemPartition.stop(concurrencyControl),
        (ok, error) -> {
          brokerShutdownContext.setSystemPartition(null);
          final var stopError = storeError != null ? storeError : error;
          final var topology = topologyManager;
          topologyManager = null;
          if (topology == null) {
            complete(shutdownFuture, brokerShutdownContext, stopError);
            return;
          }
          concurrencyControl.runOnCompletion(
              topology.closeAsync(),
              (closed, topologyError) ->
                  complete(
                      shutdownFuture,
                      brokerShutdownContext,
                      stopError != null ? stopError : topologyError));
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
