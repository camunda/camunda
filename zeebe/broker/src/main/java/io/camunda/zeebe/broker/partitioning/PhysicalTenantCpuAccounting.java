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
import io.camunda.zeebe.dynamic.config.ClusterConfigurationUpdateNotifier.ClusterConfigurationUpdateListener;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.scheduler.cpu.CpuUsage;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Charges the CPU use of each active tenant pool to that tenant's local replica budget.
 *
 * <p>Locking invariant: {@code this} guards only short in-memory bookkeeping ({@code pools}, {@code
 * localReplicaCounts}, {@code desired}, and {@code revision}). Never hold it across scheduler
 * lookups, topology computation, or sampler calls so locks never nest across components.
 */
public final class PhysicalTenantCpuAccounting
    implements ClusterConfigurationUpdateListener, PoolListener, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(PhysicalTenantCpuAccounting.class);
  private static final Duration SAMPLE_PERIOD = Duration.ofMillis(100);
  private static final Duration MAX_REPAY_TIME = Duration.ofSeconds(1);

  private final MemberId localMember;
  private final Map<String, Double> shares;
  private final ThreadGroupCpuSampler sampler;
  private final PhysicalTenantActorSchedulers schedulers;

  // Stamp a notification before resolving its input; reads may finish out of order.
  private final AtomicLong eventSequence = new AtomicLong();

  @GuardedBy("this")
  private final Map<String, Pool> pools = new HashMap<>();

  @GuardedBy("this")
  private final Map<String, Registration> desired = new HashMap<>();

  @GuardedBy("this")
  private long topologyEvent;

  @GuardedBy("this")
  private long revision;

  @GuardedBy("this")
  private Map<String, Integer> localReplicaCounts;

  @GuardedBy("this")
  private boolean closed;

  public PhysicalTenantCpuAccounting(
      final MemberId localMember,
      final Map<String, Double> shares,
      final CurrentClusterConfiguration initialConfiguration,
      final PhysicalTenantActorSchedulers schedulers) {
    this(
        localMember,
        shares,
        initialConfiguration,
        schedulers,
        new ThreadGroupCpuSampler(SAMPLE_PERIOD, MAX_REPAY_TIME));
  }

  PhysicalTenantCpuAccounting(
      final MemberId localMember,
      final Map<String, Double> shares,
      final CurrentClusterConfiguration initialConfiguration,
      final PhysicalTenantActorSchedulers schedulers,
      final ThreadGroupCpuSampler sampler) {
    this.localMember = localMember;
    this.shares = Map.copyOf(shares);
    this.sampler = sampler;
    this.schedulers = schedulers;
    localReplicaCounts = initialConfiguration.partitionCountsByTenant(localMember);
  }

  public void start() {
    sampler.start();
  }

  @Override
  public void onPoolChanged(final String physicalTenantId) {
    if (!shares.containsKey(physicalTenantId)) {
      return;
    }
    final long event = eventSequence.incrementAndGet();
    final var group = schedulers.threadGroupOf(physicalTenantId).orElse(null);
    final Update update;
    synchronized (this) {
      final var previous = pools.get(physicalTenantId);
      if (closed || (previous != null && previous.event() >= event)) {
        return;
      }
      pools.put(physicalTenantId, new Pool(event, group));
      if (group == (previous == null ? null : previous.group())) {
        return;
      }
      revision++;
      updateRegistration(physicalTenantId, group);
      update = new Update(revision, Map.copyOf(desired));
    }
    apply(update);
  }

  @Override
  public void onClusterConfigurationUpdated(final CurrentClusterConfiguration configuration) {
    final long event = eventSequence.incrementAndGet();
    final var replicas = configuration.partitionCountsByTenant(localMember);
    final Update update;
    synchronized (this) {
      if (closed || event <= topologyEvent) {
        return;
      }
      topologyEvent = event;
      localReplicaCounts = replicas;
      revision++;
      pools.forEach((id, pool) -> updateRegistration(id, pool.group()));
      update = new Update(revision, Map.copyOf(desired));
    }
    apply(update);
  }

  /** Returns the latest sample, or empty when the tenant does not have a sampled local pool. */
  public Optional<CpuUsage> usage(final String physicalTenantId) {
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
  }

  @GuardedBy("this")
  private void updateRegistration(final String id, final @Nullable ThreadGroup group) {
    final int replicas = localReplicaCounts.getOrDefault(id, 0);
    if (group == null || replicas == 0) {
      desired.remove(id);
      return;
    }
    final double cpus = replicas * shares.get(id);
    final var previous = desired.get(id);
    // Preserve the baseline on quota changes, but distinguish a pool that went through zero
    // replicas even if the sampler receives the next positive quota before the removal.
    final long generation =
        previous != null && previous.group() == group ? previous.generation() : revision;
    desired.put(id, new Registration(group, cpus, generation));
  }

  private void apply(final Update update) {
    try {
      sampler.reconcileRegistrations(update.revision(), update.registrations());
    } catch (final RuntimeException e) {
      // A failed baseline read must not stop partition startup or topology updates. A later
      // topology update can retry registration.
      LOG.warn("Failed to reconcile physical tenant CPU accounting", e);
    }
  }

  private record Pool(long event, @Nullable ThreadGroup group) {}

  private record Update(long revision, Map<String, Registration> registrations) {}
}
