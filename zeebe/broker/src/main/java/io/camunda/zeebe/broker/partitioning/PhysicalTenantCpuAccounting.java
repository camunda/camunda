/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.PoolListener;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.dynamic.config.ClusterConfigurationUpdateNotifier.ClusterConfigurationUpdateListener;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.scheduler.cpu.CpuBudgetMetrics;
import io.camunda.zeebe.scheduler.cpu.CpuUsage;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Target;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Charges the CPU use of each active tenant pool to that tenant's local replica budget.
 *
 * <p>The accounting monitor serializes bookkeeping and snapshot publication. Pool lookup and
 * publication do not acquire another monitor. Sampler shutdown and metric cleanup run outside the
 * accounting monitor.
 */
public final class PhysicalTenantCpuAccounting
    implements ClusterConfigurationUpdateListener, PoolListener, AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(PhysicalTenantCpuAccounting.class);
  private static final Duration MAX_REPAY_TIME = Duration.ofSeconds(1);

  private final MemberId localMember;
  private final Map<String, Double> shares;
  private final ThreadGroupCpuSampler sampler;
  private final PhysicalTenantActorSchedulers schedulers;
  private final CpuBudgetMetrics metrics;
  private final BrokerCpuMetrics brokerMetrics;

  @GuardedBy("this")
  private final Map<String, TenantScheduler> pools = new HashMap<>();

  @GuardedBy("this")
  private final Map<String, Registration> desired = new HashMap<>();

  @GuardedBy("this")
  private long generation;

  @GuardedBy("this")
  private Map<String, Integer> localReplicaCounts;

  @GuardedBy("this")
  private boolean closed;

  public PhysicalTenantCpuAccounting(
      final MemberId localMember,
      final Map<String, Double> shares,
      final CurrentClusterConfiguration initialConfiguration,
      final PhysicalTenantActorSchedulers schedulers,
      final Duration samplePeriod,
      final double reservedFraction,
      final MeterRegistry meterRegistry) {
    this(
        localMember,
        shares,
        initialConfiguration,
        schedulers,
        new ThreadGroupCpuSampler(samplePeriod, MAX_REPAY_TIME),
        meterRegistry,
        ContainerCpuCapacity.effectiveCapacity(Runtime.getRuntime().availableProcessors()),
        reservedFraction);
  }

  PhysicalTenantCpuAccounting(
      final MemberId localMember,
      final Map<String, Double> shares,
      final CurrentClusterConfiguration initialConfiguration,
      final PhysicalTenantActorSchedulers schedulers,
      final ThreadGroupCpuSampler sampler,
      final MeterRegistry meterRegistry,
      final int processors,
      final double reservedFraction) {
    this(
        localMember,
        shares,
        initialConfiguration,
        schedulers,
        sampler,
        meterRegistry,
        new ContainerCpuCapacity(processors, 1),
        reservedFraction);
  }

  PhysicalTenantCpuAccounting(
      final MemberId localMember,
      final Map<String, Double> shares,
      final CurrentClusterConfiguration initialConfiguration,
      final PhysicalTenantActorSchedulers schedulers,
      final ThreadGroupCpuSampler sampler,
      final MeterRegistry meterRegistry,
      final ContainerCpuCapacity capacity,
      final double reservedFraction) {
    this.localMember = localMember;
    this.shares = Map.copyOf(shares);
    this.sampler = sampler;
    this.schedulers = schedulers;
    metrics = new CpuBudgetMetrics(meterRegistry);
    brokerMetrics = new BrokerCpuMetrics(meterRegistry, capacity, reservedFraction);
    localReplicaCounts = initialConfiguration.partitionCountsByTenant(localMember);
    brokerMetrics.update(this.shares, localReplicaCounts);
  }

  public void start() {
    sampler.start();
  }

  @Override
  public synchronized void onPoolChanged(final String physicalTenantId) {
    if (closed || !shares.containsKey(physicalTenantId)) {
      return;
    }
    // Notifications can arrive out of order; read the current pool under the accounting lock.
    final var pool = schedulers.activePool(physicalTenantId).orElse(null);
    final var previous =
        pool == null ? pools.remove(physicalTenantId) : pools.put(physicalTenantId, pool);
    if (pool != previous) {
      updateRegistration(physicalTenantId, pool);
      sampler.publishRegistrations(Map.copyOf(desired));
    }
  }

  /** The topology actor serializes the initial replay and subsequent updates. */
  @Override
  public synchronized void onClusterConfigurationUpdated(
      final CurrentClusterConfiguration configuration) {
    if (closed) {
      return;
    }
    localReplicaCounts = configuration.partitionCountsByTenant(localMember);
    brokerMetrics.update(this.shares, localReplicaCounts);
    pools.forEach(this::updateRegistration);
    sampler.publishRegistrations(Map.copyOf(desired));
  }

  /** Returns the latest sample, or empty when the tenant does not have a sampled local pool. */
  Optional<CpuUsage> usage(final String physicalTenantId) {
    return sampler.usage(physicalTenantId);
  }

  @Override
  public void close() {
    synchronized (this) {
      closed = true;
      pools.clear();
      desired.clear();
    }
    sampler.close();
    metrics.close();
    brokerMetrics.close();
  }

  @GuardedBy("this")
  private void updateRegistration(final String id, final @Nullable TenantScheduler pool) {
    final int replicas = localReplicaCounts.getOrDefault(id, 0);
    if (pool == null || replicas == 0) {
      desired.remove(id);
      metrics.remove(id);
      return;
    }
    final var share = shares.get(id);
    // Use decimal configuration values so a budget exactly at pool capacity does not warn.
    final var budget = BigDecimal.valueOf(share).multiply(BigDecimal.valueOf(replicas));
    final double cpus = budget.doubleValue();
    final var tenantMetrics = metrics.register(id);
    tenantMetrics.setLimitCpus(cpus);

    final var previous = desired.get(id);
    // Preserve the baseline on quota changes, but distinguish a pool that went through zero
    // replicas even if the sampler receives the next positive quota before the removal. Each pool
    // creates its own group and gate, so the group identifies the pool.
    final var target =
        previous != null && previous.target().group() == pool.threadGroup()
            ? previous.target()
            : new Target(pool.threadGroup(), ++generation, pool.scheduler().cpuBudgetGate());
    if (budget.compareTo(BigDecimal.valueOf(pool.workerCount())) > 0
        && (previous == null || previous.target() != target || previous.cpus() != cpus)) {
      LOGGER.warn(
          "Physical tenant '{}' has a CPU budget of {} cores (share {} × {} local replicas), exceeding its actor pool capacity of {} worker threads. The budget is unchanged.",
          id,
          cpus,
          share,
          replicas,
          pool.workerCount());
    }
    desired.put(id, new Registration(target, cpus, tenantMetrics));
  }
}
