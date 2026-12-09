/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.CpuBudgetGate;
import io.camunda.zeebe.scheduler.cpu.CpuUsage;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

final class PhysicalTenantCpuAccountingTest {

  private static final String TENANT = "tenanta";
  private static final MemberId LOCAL = MemberId.from("0");
  private static final MemberId REMOTE = MemberId.from("1");
  private static final double SHARE = 0.25;

  private final PhysicalTenantActorSchedulers schedulers =
      mock(PhysicalTenantActorSchedulers.class);
  private final ThreadGroupCpuSampler sampler = mock(ThreadGroupCpuSampler.class);
  private final TenantScheduler pool = newPool();

  @Test
  void shouldRegisterQuotaFromLocalReplicasAndReconcileOnTopologyChanges() {
    try (final var accounting = accountingWithReplicas(2)) {
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
      accounting.onPoolChanged(TENANT);
      verify(sampler).publishRegistrations(registration(pool, 0.5, 1));

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));
      verify(sampler).publishRegistrations(registration(pool, 0.75, 1));

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(0));
      verify(sampler).publishRegistrations(Map.of());

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(1));
      verify(sampler).publishRegistrations(registration(pool, SHARE, 2));
    }
  }

  @Test
  void shouldNotRegisterUntilPoolIsActiveAndUnregisterWhenReleased() {
    try (final var accounting = accountingWithReplicas(1)) {
      verifyNoInteractions(sampler);
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(2));
      verify(sampler).publishRegistrations(Map.of());

      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
      accounting.onPoolChanged(TENANT);
      verify(sampler).publishRegistrations(registration(pool, 0.5, 1));
      when(schedulers.activePool(TENANT)).thenReturn(Optional.empty());
      accounting.onPoolChanged(TENANT);
      verify(sampler, times(2)).publishRegistrations(Map.of());

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));
      verify(sampler, times(3)).publishRegistrations(Map.of());
    }
  }

  @Test
  void shouldOnlyPublishWhenTheCurrentPoolChanges() {
    // given
    final var replacement = newPool();
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
    try (final var accounting = accountingWithReplicas(1)) {
      accounting.onPoolChanged(TENANT);

      // when
      when(schedulers.activePool(TENANT)).thenReturn(Optional.of(replacement));
      accounting.onPoolChanged(TENANT);
      accounting.onPoolChanged(TENANT);

      // then
      verify(sampler).publishRegistrations(registration(pool, SHARE, 1));
      verify(sampler).publishRegistrations(registration(replacement, SHARE, 2));
      verifyNoMoreInteractions(sampler);
    }
  }

  private static Map<String, Registration> registration(
      final TenantScheduler pool, final double quota, final long generation) {
    return Map.of(
        TENANT,
        new Registration(pool.threadGroup(), quota, generation, pool.scheduler().cpuBudgetGate()));
  }

  private static TenantScheduler newPool() {
    final var scheduler = mock(ActorScheduler.class);
    final var gate = new CpuBudgetGate();
    when(scheduler.cpuBudgetGate()).thenReturn(gate);
    return new TenantScheduler(scheduler, new ThreadGroup(TENANT));
  }

  @Test
  void shouldExposeLatestSampleIncludingDebt() {
    try (final var accounting = accountingWithReplicas(1)) {
      final var usage = new CpuUsage(75_000_000, 25_000_000, 50_000_000);
      when(sampler.usage(TENANT)).thenReturn(Optional.of(usage));

      assertThat(accounting.usage(TENANT)).contains(usage);
    }
  }

  @Test
  void shouldCloseSamplerAndIgnoreLateNotifications() {
    // given
    final var accounting = accountingWithReplicas(1);
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(pool));
    accounting.onPoolChanged(TENANT);
    verify(sampler).publishRegistrations(registration(pool, SHARE, 1));

    final var latePool = newPool();

    // when
    accounting.close();
    when(schedulers.activePool(TENANT)).thenReturn(Optional.of(latePool));
    accounting.onPoolChanged(TENANT);
    accounting.onClusterConfigurationUpdated(topologyWithReplicas(2));

    // then
    verify(sampler).close();
    verifyNoMoreInteractions(sampler);
  }

  private PhysicalTenantCpuAccounting accountingWithReplicas(final int replicas) {
    return new PhysicalTenantCpuAccounting(
        LOCAL, Map.of(TENANT, SHARE), topologyWithReplicas(replicas), schedulers, sampler);
  }

  private static CurrentClusterConfiguration topologyWithReplicas(final int localReplicas) {
    final var partition = PartitionState.joining(1, DynamicPartitionConfig.init());
    final var local =
        IntStream.rangeClosed(1, localReplicas)
            .boxed()
            .collect(Collectors.toMap(id -> id, id -> partition));
    return CurrentClusterConfiguration.init()
        .initPartitionGroup(TENANT)
        .updatePartitionGroupConfig(
            TENANT,
            group ->
                group
                    .addMember(LOCAL, BrokerPartitionState.initialize(local))
                    .addMember(REMOTE, BrokerPartitionState.initialize(Map.of(1, partition))));
  }
}
