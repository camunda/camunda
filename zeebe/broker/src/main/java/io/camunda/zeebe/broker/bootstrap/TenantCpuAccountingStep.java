/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.broker.system.CpuAllocationConfiguration;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import java.util.HashMap;
import java.util.Map;

/** Starts accounting before any tenant partitions start and keeps it alive until they stop. */
final class TenantCpuAccountingStep extends AbstractBrokerStartupStep {

  @Override
  public String getName() {
    return "Tenant CPU Accounting";
  }

  @Override
  void startupInternal(
      final BrokerStartupContext context,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> startupFuture) {
    if (!(context.getCpuAllocationConfiguration()
        instanceof CpuAllocationConfiguration.Enabled enabled)) {
      startupFuture.complete(context);
      return;
    }

    final Map<String, Double> shares = new HashMap<>();
    for (final var tenantId : context.getPhysicalTenantIds().known()) {
      shares.put(tenantId, requireNonNull(context.getPhysicalTenantContext(tenantId).cpuShare()));
    }
    final var configurationService = context.getClusterConfigurationService();
    final var schedulers = context.getPhysicalTenantActorSchedulers();
    final var accounting =
        new PhysicalTenantCpuAccounting(
            context.getClusterServices().getMembershipService().getLocalMember().id(),
            shares,
            configurationService.getCurrentClusterConfiguration(),
            schedulers,
            enabled.samplePeriod(),
            enabled.reservedFraction(),
            context.getMeterRegistry());
    try {
      // The listener replays the latest topology, including updates since the snapshot above.
      configurationService.addUpdateListener(accounting);
      schedulers.setPoolListener(accounting);
      accounting.start();
      context.setPhysicalTenantCpuAccounting(accounting);
    } catch (final RuntimeException e) {
      stopAccounting(context, accounting);
      throw e;
    }
    startupFuture.complete(context);
  }

  @Override
  void shutdownInternal(
      final BrokerStartupContext context,
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<BrokerStartupContext> shutdownFuture) {
    final var accounting = context.getPhysicalTenantCpuAccounting();
    if (accounting != null) {
      stopAccounting(context, accounting);
      context.setPhysicalTenantCpuAccounting(null);
    }
    shutdownFuture.complete(context);
  }

  private void stopAccounting(
      final BrokerStartupContext context, final PhysicalTenantCpuAccounting accounting) {
    try (accounting) {
      context.getPhysicalTenantActorSchedulers().clearPoolListener(accounting);
      context.getClusterConfigurationService().removeUpdateListener(accounting);
    }
  }
}
