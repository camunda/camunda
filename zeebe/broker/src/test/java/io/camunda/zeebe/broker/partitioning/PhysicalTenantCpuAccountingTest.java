/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import io.camunda.zeebe.scheduler.cpu.CpuUsage;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler;
import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.Registration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
  private final ThreadGroup group = new ThreadGroup(TENANT);

  @Test
  void shouldRegisterQuotaFromLocalReplicasAndReconcileOnTopologyChanges() {
    try (final var accounting = accountingWithReplicas(2)) {
      when(schedulers.threadGroupOf(TENANT)).thenReturn(Optional.of(group));
      accounting.onPoolChanged(TENANT);
      verify(sampler).reconcileRegistrations(1, registration(group, 0.5, 1));

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));
      verify(sampler).reconcileRegistrations(2, registration(group, 0.75, 1));

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(0));
      verify(sampler).reconcileRegistrations(3, Map.of());

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(1));
      verify(sampler).reconcileRegistrations(4, registration(group, SHARE, 4));
    }
  }

  @Test
  void shouldNotRegisterUntilPoolIsActiveAndUnregisterWhenReleased() {
    try (final var accounting = accountingWithReplicas(1)) {
      verifyNoInteractions(sampler);
      accounting.onClusterConfigurationUpdated(topologyWithReplicas(2));
      verify(sampler).reconcileRegistrations(1, Map.of());

      when(schedulers.threadGroupOf(TENANT)).thenReturn(Optional.of(group));
      accounting.onPoolChanged(TENANT);
      verify(sampler).reconcileRegistrations(2, registration(group, 0.5, 2));
      when(schedulers.threadGroupOf(TENANT)).thenReturn(Optional.empty());
      accounting.onPoolChanged(TENANT);
      verify(sampler).reconcileRegistrations(3, Map.of());

      accounting.onClusterConfigurationUpdated(topologyWithReplicas(3));
      verify(sampler).reconcileRegistrations(4, Map.of());
    }
  }

  @Test
  void shouldDiscardDelayedPoolLookupAfterReplacement() throws Exception {
    final var lookupStarted = new CompletableFuture<Void>();
    final var resumeLookup = new CompletableFuture<Void>();
    final var replacement = new ThreadGroup(TENANT);
    when(schedulers.threadGroupOf(TENANT))
        .thenAnswer(
            ignored -> {
              lookupStarted.complete(null);
              resumeLookup.join();
              return Optional.of(group);
            })
        .thenReturn(Optional.of(replacement));

    try (final var accounting = accountingWithReplicas(1);
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var delayed = executor.submit(() -> accounting.onPoolChanged(TENANT));
      try {
        lookupStarted.get(10, TimeUnit.SECONDS);
        executor.submit(() -> accounting.onPoolChanged(TENANT)).get(10, TimeUnit.SECONDS);
        verify(sampler).reconcileRegistrations(1, registration(replacement, SHARE, 1));
      } finally {
        resumeLookup.complete(null);
      }
      delayed.get(10, TimeUnit.SECONDS);
      verifyNoMoreInteractions(sampler);
    }
  }

  @Test
  void shouldDiscardDelayedTopologyComputationAfterNewerTopology() throws Exception {
    final var computationStarted = new CompletableFuture<Void>();
    final var resumeComputation = new CompletableFuture<Void>();
    final var older = mock(CurrentClusterConfiguration.class);
    when(older.partitionCountsByTenant(LOCAL))
        .thenAnswer(
            ignored -> {
              computationStarted.complete(null);
              resumeComputation.join();
              return Map.of(TENANT, 2);
            });
    when(schedulers.threadGroupOf(TENANT)).thenReturn(Optional.of(group));

    try (final var accounting = accountingWithReplicas(1);
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      accounting.onPoolChanged(TENANT);
      verify(sampler).reconcileRegistrations(1, registration(group, SHARE, 1));
      final var delayed = executor.submit(() -> accounting.onClusterConfigurationUpdated(older));
      try {
        computationStarted.get(10, TimeUnit.SECONDS);
        executor
            .submit(() -> accounting.onClusterConfigurationUpdated(topologyWithReplicas(3)))
            .get(10, TimeUnit.SECONDS);
        verify(sampler).reconcileRegistrations(2, registration(group, 0.75, 1));
      } finally {
        resumeComputation.complete(null);
      }
      delayed.get(10, TimeUnit.SECONDS);
      verifyNoMoreInteractions(sampler);
    }
  }

  @Test
  void shouldHandleUnchangedPoolWhileSamplerReconciliationIsBlocked() throws Exception {
    // given
    final var reconciliationStarted = new CompletableFuture<Void>();
    final var resumeReconciliation = new CompletableFuture<Void>();
    when(schedulers.threadGroupOf(TENANT)).thenReturn(Optional.of(group));
    doAnswer(
            ignored -> {
              reconciliationStarted.complete(null);
              resumeReconciliation.join();
              return null;
            })
        .when(sampler)
        .reconcileRegistrations(1, registration(group, SHARE, 1));

    try (final var accounting = accountingWithReplicas(1);
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      // when
      final var delayed = executor.submit(() -> accounting.onPoolChanged(TENANT));
      try {
        reconciliationStarted.get(10, TimeUnit.SECONDS);
        executor.submit(() -> accounting.onPoolChanged(TENANT)).get(10, TimeUnit.SECONDS);
      } finally {
        resumeReconciliation.complete(null);
      }
      delayed.get(10, TimeUnit.SECONDS);

      // then
      verify(sampler).reconcileRegistrations(1, registration(group, SHARE, 1));
      verifyNoMoreInteractions(sampler);
    }
  }

  private static Map<String, Registration> registration(
      final ThreadGroup group, final double quota, final long generation) {
    return Map.of(TENANT, new Registration(group, quota, generation));
  }

  @Test
  void shouldExposeLatestSampleIncludingDebt() {
    try (final var accounting = accountingWithReplicas(1)) {
      final var usage = new CpuUsage(75_000_000, 25_000_000, 50_000_000);
      when(sampler.usage(TENANT)).thenReturn(Optional.of(usage));

      assertThat(accounting.usage(TENANT)).contains(usage);
    }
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
