/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.actor;

import io.camunda.application.commons.actor.ActorIdleStrategyConfiguration.IdleStrategySupplier;
import io.camunda.application.commons.configuration.ActorPoolSizing;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.util.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@VisibleForTesting
public final class ActorSchedulerConfiguration {

  private static final String GATEWAY_THREAD_NAME_PREFIX = "gateway-";

  private final SchedulerConfiguration schedulerConfiguration;
  private final IdleStrategySupplier idleStrategySupplier;
  private final ActorClockConfiguration actorClockConfiguration;
  private final MeterRegistry registry;

  @Autowired
  public ActorSchedulerConfiguration(
      final SchedulerConfiguration schedulerConfiguration,
      final IdleStrategySupplier idleStrategySupplier,
      final ActorClockConfiguration actorClockConfiguration,
      final MeterRegistry registry) {
    this.schedulerConfiguration = schedulerConfiguration;
    this.idleStrategySupplier = idleStrategySupplier;
    this.actorClockConfiguration = actorClockConfiguration;
    this.registry = registry;
  }

  @Bean(destroyMethod = "close")
  public ActorScheduler scheduler() {
    final var scheduler =
        newScheduler(schedulerConfiguration.schedulerPrefix())
            .setCpuBoundActorThreadCount(schedulerConfiguration.cpuThreads())
            .setIoBoundActorThreadCount(schedulerConfiguration.ioThreads())
            .build();
    scheduler.start();
    return scheduler;
  }

  @Bean(destroyMethod = "close")
  public GatewayActorScheduler gatewayActorScheduler(
      final ActorScheduler scheduler,
      final PhysicalTenantActorSchedulers physicalTenantActorSchedulers) {
    final var gatewayCpuThreads = schedulerConfiguration.gatewayCpuThreads();
    if (gatewayCpuThreads <= 0) {
      return GatewayActorScheduler.shared(scheduler);
    }

    final var gatewayScheduler =
        newScheduler("Gateway")
            .setCpuBoundActorThreadCount(gatewayCpuThreads)
            .setIoBoundActorThreadCount(0)
            .setActorThreadFactory(new DefaultActorThreadFactory(GATEWAY_THREAD_NAME_PREFIX))
            .build();
    gatewayScheduler.start();
    if (!schedulerConfiguration.tenantGatewayActorPoolEnabled()) {
      return GatewayActorScheduler.dedicated(gatewayScheduler);
    }

    return GatewayActorScheduler.dedicatedWithTenantPools(
        gatewayScheduler,
        physicalTenantActorSchedulers,
        (physicalTenantId, tenantGroup) -> {
          final var gatewayGroup = new ThreadGroup(tenantGroup, "gateway-" + physicalTenantId);
          return newScheduler("Gateway")
              .setSchedulerName(
                  String.format("Gateway-%s-%s", schedulerConfiguration.nodeId(), physicalTenantId))
              .setCpuBoundActorThreadCount(1)
              .setIoBoundActorThreadCount(0)
              .setActorThreadFactory(
                  new DefaultActorThreadFactory(
                      GATEWAY_THREAD_NAME_PREFIX + physicalTenantId + "-", gatewayGroup))
              .build();
        });
  }

  /**
   * The schedulers of the physical tenants. With the tenant pool disabled, all tenants use the
   * scheduler of the broker. Otherwise each tenant gets a scheduler of its own, named after the
   * broker-wide one and the tenant, when its first partition actor is submitted.
   *
   * <p>The sizing is taken as an {@link ObjectProvider} because the pools can only be enabled from
   * the broker configuration, which a standalone gateway does not have: the gateway runs without
   * the {@code broker} profile, so it has no {@link ActorPoolSizing} bean and must not need one.
   */
  @Bean
  public PhysicalTenantActorSchedulers physicalTenantActorSchedulers(
      final ActorScheduler scheduler,
      final PhysicalTenantResolver physicalTenantResolver,
      final ObjectProvider<ActorPoolSizing> actorPoolSizingProvider) {
    if (!schedulerConfiguration.tenantActorPoolEnabled()) {
      return PhysicalTenantActorSchedulers.shared(scheduler);
    }

    final var actorPoolSizing = actorPoolSizingProvider.getObject();
    // a fixed parent keeps the tenant groups siblings, whichever thread creates them
    final var tenantThreadGroups = new ThreadGroup("physical-tenants");
    return PhysicalTenantActorSchedulers.dedicated(
        physicalTenantId -> {
          final var tenantActorPool =
              physicalTenantResolver.forPhysicalTenant(physicalTenantId).getSystem().getActorPool();
          tenantActorPool.validate();
          // no floor like the shared pool has: a tenant pool only runs the actors of its own
          // partitions, so one replica needs one thread
          final int defaultThreadCount = actorPoolSizing.tenantDefaultCount(physicalTenantId);
          final var group =
              new ThreadGroup(tenantThreadGroups, "physical-tenant-" + physicalTenantId);
          final var tenantScheduler =
              newScheduler(schedulerConfiguration.schedulerPrefix())
                  .setSchedulerName(
                      String.format(
                          "%s-%s-%s",
                          schedulerConfiguration.schedulerPrefix(),
                          schedulerConfiguration.nodeId(),
                          physicalTenantId))
                  .setCpuBoundActorThreadCount(
                      Objects.requireNonNullElse(
                          tenantActorPool.getCpuThreadCount(), defaultThreadCount))
                  .setIoBoundActorThreadCount(
                      Objects.requireNonNullElse(
                          tenantActorPool.getIoThreadCount(), defaultThreadCount))
                  .setActorThreadFactory(
                      new DefaultActorThreadFactory(physicalTenantId + "-", group))
                  .build();
          return new TenantScheduler(tenantScheduler, group);
        });
  }

  private ActorScheduler.ActorSchedulerBuilder newScheduler(final String prefix) {
    return ActorScheduler.newActorScheduler()
        .setActorClock(actorClockConfiguration.getClock().orElse(null))
        .setMeterRegistry(schedulerConfiguration.metricsEnabled() ? registry : null)
        .setSchedulerName(String.format("%s-%s", prefix, schedulerConfiguration.nodeId()))
        .setIdleStrategySupplier(idleStrategySupplier);
  }

  /** Scheduler naming, available to Atomix before partition-based pool sizing is possible. */
  public record SchedulerIdentity(String prefix, String nodeId) {
    public String name() {
      return "%s-%s".formatted(prefix, nodeId);
    }
  }

  /**
   * @param gatewayCpuThreads the CPU threads of a separate scheduler for the gateway side, see
   *     {@link GatewayActorScheduler}. With 0, the gateway side uses the scheduler of this
   *     configuration.
   * @param tenantActorPoolEnabled whether each physical tenant gets a scheduler of its own, see
   *     {@link PhysicalTenantActorSchedulers}
   * @param tenantGatewayActorPoolEnabled whether each active physical tenant also gets a dedicated
   *     gateway scheduler in a subgroup of its {@link ThreadGroup} for CPU accounting (enabled only
   *     when {@code camunda.system.cpu-allocation.mode} is {@code fixed} and the embedded gateway
   *     is active)
   */
  public record SchedulerConfiguration(
      int cpuThreads,
      int ioThreads,
      int gatewayCpuThreads,
      boolean metricsEnabled,
      String schedulerPrefix,
      String nodeId,
      boolean tenantActorPoolEnabled,
      boolean tenantGatewayActorPoolEnabled) {

    public SchedulerConfiguration(
        final int cpuThreads,
        final int ioThreads,
        final int gatewayCpuThreads,
        final boolean metricsEnabled,
        final String schedulerPrefix,
        final String nodeId,
        final boolean tenantActorPoolEnabled) {
      this(
          cpuThreads,
          ioThreads,
          gatewayCpuThreads,
          metricsEnabled,
          schedulerPrefix,
          nodeId,
          tenantActorPoolEnabled,
          false);
    }
  }
}
