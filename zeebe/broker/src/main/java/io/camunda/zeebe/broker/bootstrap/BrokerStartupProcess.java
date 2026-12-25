/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.partitioning.PartitionManagerImpl;
import io.camunda.zeebe.broker.system.monitoring.BrokerStepMetrics;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.startup.StartupProcess;
import io.camunda.zeebe.scheduler.startup.StartupStep;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.slf4j.Logger;

/**
 * Starts and stops the services of a broker in two parts. The core part lets the broker take part
 * in the cluster and report its health: the cluster services, the cluster behavior and the health
 * check service. The gated part starts everything else, from the system partition to the partitions
 * and the services that use them, once the core part has started.
 *
 * <p>The gated part does not start on a broker that {@link ClusterBehaviorCheckStep} refused,
 * because its binary misses a capability that the cluster has enabled. Such a broker runs only the
 * core part.
 *
 * <p>The stop runs the parts in reverse: first the gated part, if it started, then the core part. A
 * stop during the core part keeps the gated part from starting.
 */
public final class BrokerStartupProcess {

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;

  private final StartupProcess<BrokerStartupContext> coreProcess;
  private final StartupProcess<BrokerStartupContext> gatedProcess;
  private final ConcurrencyControl concurrencyControl;

  private BrokerStartupContext context;
  private boolean gatedStarted;
  private ActorFuture<Void> stopFuture;

  public BrokerStartupProcess(final BrokerStartupContext brokerStartupContext) {
    this(brokerStartupContext, buildCoreSteps(), buildGatedSteps(brokerStartupContext));
  }

  BrokerStartupProcess(
      final BrokerStartupContext brokerStartupContext,
      final List<StartupStep<BrokerStartupContext>> coreSteps,
      final List<StartupStep<BrokerStartupContext>> gatedSteps) {
    concurrencyControl = brokerStartupContext.getConcurrencyControl();
    context = brokerStartupContext;

    final var brokerStepMetrics = new BrokerStepMetrics(context.getMeterRegistry());
    coreProcess = new StartupProcess<>(LOG, withMetrics(brokerStepMetrics, coreSteps));
    gatedProcess = new StartupProcess<>(LOG, withMetrics(brokerStepMetrics, gatedSteps));
  }

  private static List<StartupStep<BrokerStartupContext>> withMetrics(
      final BrokerStepMetrics brokerStepMetrics,
      final List<StartupStep<BrokerStartupContext>> steps) {
    return steps.stream()
        .<StartupStep<BrokerStartupContext>>map(
            step -> new BrokerStepMetricDecorator(brokerStepMetrics, step))
        .toList();
  }

  private static List<StartupStep<BrokerStartupContext>> buildCoreSteps() {
    return List.of(
        new ClusterServicesStep(),
        new ClusterBehaviorTrackerStep(),
        new ClusterBehaviorCheckStep(),
        new LocalViewGossipStep(),
        new MonitoringServerStep());
  }

  private static List<StartupStep<BrokerStartupContext>> buildGatedSteps(
      final BrokerStartupContext startupContext) {
    final var result = new ArrayList<StartupStep<BrokerStartupContext>>();

    result.add(new SystemPartitionStep());
    result.add(new ClusterConfigurationManagerStep());
    result.add(new TenantCpuAccountingStep());

    // must be executed before any disk space usage listeners are registered
    result.add(new DiskSpaceUsageMonitorStep());

    result.add(new SystemPartitionHealthStep());

    result.add(new ApiMessagingServiceStep());
    result.add(new RequestIdGeneratorStep());
    result.add(new RebalanceCoordinatorStep());
    result.add(new GatewayBrokerTransportStep());

    result.add(new JobStreamServiceStep());
    result.add(new PartitionGroupMigrationStep());
    result.add(new RocksDbResourcesStep());
    for (final String physicalTenantId : startupContext.getPhysicalTenantIds().known()) {
      result.add(new PartitionManagerStep(physicalTenantId));
    }
    result.add(new BrokerAdminServiceStep());
    result.add(new CheckpointSchedulerServiceStep());

    return result;
  }

  /**
   * @return the context of the started broker, or {@code null} for a refused broker, which has no
   *     partitions
   */
  public ActorFuture<BrokerContext> start() {
    final ActorFuture<BrokerContext> result = concurrencyControl.createFuture();

    concurrencyControl.runOnCompletion(
        coreProcess.startup(concurrencyControl, context),
        (coreContext, error) -> {
          if (error != null) {
            result.completeExceptionally(error);
          } else if (stopFuture != null) {
            // the core part can finish its last step after the stop was called
            LOG.info("Aborting startup process because shutdown was called");
            result.completeExceptionally(
                new CancellationException("Aborting startup process because shutdown was called"));
          } else {
            context = coreContext;
            if (context.getHealthCheckService().isRefused()) {
              result.complete(null);
            } else {
              startGatedPart(result);
            }
          }
        });
    return result;
  }

  private void startGatedPart(final ActorFuture<BrokerContext> result) {
    gatedStarted = true;
    concurrencyControl.runOnCompletion(
        gatedProcess.startup(concurrencyControl, context),
        (gatedContext, error) -> {
          if (error != null) {
            result.completeExceptionally(error);
          } else {
            context = gatedContext;
            result.complete(createBrokerContext(gatedContext));
          }
        });
  }

  public ActorFuture<Void> stop() {
    if (stopFuture != null) {
      return stopFuture;
    }

    stopFuture = concurrencyControl.createFuture();
    if (gatedStarted) {
      concurrencyControl.runOnCompletion(
          gatedProcess.shutdown(concurrencyControl, context),
          (gatedContext, gatedError) ->
              stopCorePart(gatedError == null ? gatedContext : context, gatedError));
    } else {
      stopCorePart(context, null);
    }
    return stopFuture;
  }

  private void stopCorePart(
      final BrokerStartupContext shutdownContext, final Throwable gatedError) {
    concurrencyControl.runOnCompletion(
        coreProcess.shutdown(concurrencyControl, shutdownContext),
        (ignored, coreError) -> {
          if (gatedError == null && coreError == null) {
            stopFuture.complete(null);
          } else if (gatedError == null) {
            stopFuture.completeExceptionally(coreError);
          } else {
            if (coreError != null) {
              gatedError.addSuppressed(coreError);
            }
            stopFuture.completeExceptionally(gatedError);
          }
        });
  }

  private BrokerContext createBrokerContext(final BrokerStartupContext bsc) {
    return new BrokerContextImpl(
        bsc.getDiskSpaceUsageMonitor(),
        bsc.getClusterServices(),
        bsc.getPartitionManagers().get(PartitionManagerImpl.DEFAULT_GROUP_NAME),
        bsc.getPartitionManagers(),
        bsc.getBrokerAdminService(PartitionManagerImpl.DEFAULT_GROUP_NAME),
        bsc.getApiMessagingService(),
        bsc.getSystemPartition(),
        bsc.getMetaStore());
  }
}
