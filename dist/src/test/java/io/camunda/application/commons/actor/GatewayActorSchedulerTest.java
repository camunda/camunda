/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.actor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.camunda.application.commons.actor.ActorIdleStrategyConfiguration.IdleStrategySupplier;
import io.camunda.application.commons.configuration.ActorPoolSizing;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantCpuAccounting;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.dynamic.config.state.BrokerPartitionState;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.config.state.PartitionState;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.cpu.CpuBudgetMetricsDoc;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

final class GatewayActorSchedulerTest {

  private static final String TENANT_A = "tenanta";
  private static final String TENANT_B = "tenantb";
  private static final MemberId LOCAL_MEMBER = MemberId.from("0");

  @TempDir private Path dataDirectory;

  private ActorScheduler sharedScheduler;
  private PhysicalTenantActorSchedulers tenantSchedulers;
  private GatewayActorScheduler gatewayActorScheduler;

  @AfterEach
  void tearDown() throws Exception {
    if (gatewayActorScheduler != null) {
      gatewayActorScheduler.close();
    }
    if (tenantSchedulers != null) {
      tenantSchedulers.close();
    }
    if (sharedScheduler != null) {
      sharedScheduler.close();
    }
    UnifiedConfigurationHelper.setCustomEnvironment(null);
  }

  @Test
  void shouldNotCreatePerTenantGatewaySchedulersWhenCpuAllocationIsDisabled() throws Exception {
    // given - cpu-allocation.mode=none (tenantGatewayActorPoolEnabled=false)
    final var config = createConfiguration(false);
    sharedScheduler = config.scheduler();
    tenantSchedulers =
        config.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver(), providerOf(sizing()));
    gatewayActorScheduler = config.gatewayActorScheduler(sharedScheduler, tenantSchedulers);

    // Activate tenant A's partition pool
    submitAndAwaitThread(tenantSchedulers.schedulingService(TENANT_A));

    // when - then
    assertThat(gatewayActorScheduler.tenantScheduler(TENANT_A)).isEmpty();
    assertThat(gatewayActorScheduler.tenantScheduler(TENANT_B)).isEmpty();
  }

  @Test
  void shouldPlacePerTenantGatewayThreadsInChildThreadGroupAndStopOnRelease() throws Exception {
    // given - cpu-allocation.mode=fixed (tenantGatewayActorPoolEnabled=true)
    final var config = createConfiguration(true);
    sharedScheduler = config.scheduler();
    tenantSchedulers =
        config.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver(), providerOf(sizing()));
    gatewayActorScheduler = config.gatewayActorScheduler(sharedScheduler, tenantSchedulers);

    // Before tenant A has a local pool, no per-tenant gateway scheduler is created
    assertThat(gatewayActorScheduler.tenantScheduler(TENANT_A)).isEmpty();

    // Activate tenant A's partition pool
    submitAndAwaitThread(tenantSchedulers.schedulingService(TENANT_A));
    final var tenantAGroup = tenantSchedulers.threadGroupOf(TENANT_A).orElseThrow();

    // when
    final var tenantAGateway = gatewayActorScheduler.tenantScheduler(TENANT_A).orElseThrow();
    final var gatewayThread = submitAndAwaitThread(tenantAGateway);
    final var actorClosed = new CompletableFuture<Void>();
    final var trackedActor =
        new Actor() {
          @Override
          protected void onActorClosing() {
            actorClosed.complete(null);
          }
        };
    tenantAGateway.submitActor(trackedActor).join(10, TimeUnit.SECONDS);

    // then - gateway thread runs in a child group of physical-tenant-tenanta
    assertThat(gatewayThread.getName()).isEqualTo("gateway-" + TENANT_A + "-zb-actors-0");
    assertThat(gatewayThread.getThreadGroup().getName()).isEqualTo("gateway-" + TENANT_A);
    assertThat(gatewayThread.getThreadGroup().getParent()).isSameAs(tenantAGroup);
    assertThat(gatewayActorScheduler.tenantScheduler(TENANT_B)).isEmpty();

    // when - tenant A's pool is released
    tenantSchedulers.release(TENANT_A).get(10, TimeUnit.SECONDS);

    // then - submitted tenant actors are closed and tenant A's gateway scheduler is removed
    assertThat(actorClosed).isCompleted();
    assertThat(trackedActor.isActorClosed()).isTrue();
    assertThat(gatewayActorScheduler.tenantScheduler(TENANT_A)).isEmpty();
  }

  @Test
  void shouldChargeTenantAGatewayActorCpuToTenantAWithoutAffectingTenantB() throws Exception {
    // given - cpu-allocation.mode=fixed with two active tenants registered in accounting
    final var meterRegistry = new SimpleMeterRegistry();
    final var config = createConfiguration(true);
    sharedScheduler = config.scheduler();
    tenantSchedulers =
        config.physicalTenantActorSchedulers(
            sharedScheduler, tenantResolver(), providerOf(sizing()));
    gatewayActorScheduler = config.gatewayActorScheduler(sharedScheduler, tenantSchedulers);

    final var topology = topologyWithLocalReplicaFor(TENANT_A, TENANT_B);
    try (final var accounting =
        new PhysicalTenantCpuAccounting(
            LOCAL_MEMBER,
            Map.of(TENANT_A, 1.0, TENANT_B, 1.0),
            topology,
            tenantSchedulers,
            Duration.ofMillis(20),
            meterRegistry)) {
      tenantSchedulers.setPoolListener(accounting);
      accounting.start();

      // Start both tenants' partition pools so both ThreadGroups are registered
      submitAndAwaitThread(tenantSchedulers.schedulingService(TENANT_A));
      submitAndAwaitThread(tenantSchedulers.schedulingService(TENANT_B));
      final var tenantAGateway = gatewayActorScheduler.tenantScheduler(TENANT_A).orElseThrow();
      final var tenantBGateway = gatewayActorScheduler.tenantScheduler(TENANT_B).orElseThrow();
      // Start tenant B's gateway thread too, then leave it idle
      submitAndAwaitThread(tenantBGateway);

      // Wait for initial baseline samples of both tenants
      await("both tenants are sampled")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> {
                assertThat(periodsCounter(meterRegistry, TENANT_A)).isGreaterThanOrEqualTo(2.0);
                assertThat(periodsCounter(meterRegistry, TENANT_B)).isGreaterThanOrEqualTo(2.0);
              });

      final double tenantAUsedBefore = usedCounter(meterRegistry, TENANT_A);
      final double tenantBUsedBefore = usedCounter(meterRegistry, TENANT_B);

      // when - burn CPU on tenant A's gateway actor thread while tenant B stays idle
      final var keepBurning = new AtomicBoolean(true);
      final var burnStarted = new CompletableFuture<Void>();
      tenantAGateway.submitActor(
          new Actor() {
            @Override
            protected void onActorStarted() {
              burnStarted.complete(null);
              long sink = 0;
              while (keepBurning.get()) {
                for (int i = 0; i < 10_000; i++) {
                  sink += i * 31L;
                }
              }
              if (sink == Long.MIN_VALUE) {
                throw new AssertionError("unreachable");
              }
            }
          });
      burnStarted.get(10, TimeUnit.SECONDS);

      try {
        // then - tenant A's camunda.cpu.budget.used increases significantly (>= 50ms CPU)
        await("tenant A gateway CPU is charged to tenant A")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(usedCounter(meterRegistry, TENANT_A) - tenantAUsedBefore)
                        .isGreaterThan(0.05));
      } finally {
        keepBurning.set(false);
      }

      // and tenant B's budget was not consumed by tenant A's gateway work
      final double tenantBUsedDelta = usedCounter(meterRegistry, TENANT_B) - tenantBUsedBefore;
      assertThat(tenantBUsedDelta).isLessThan(0.02);
    }
  }

  private ActorSchedulerConfiguration createConfiguration(
      final boolean tenantGatewayActorPoolEnabled) {
    return new ActorSchedulerConfiguration(
        new ActorSchedulerConfiguration.SchedulerConfiguration(
            1, 1, 1, false, "Broker", "0", true, tenantGatewayActorPoolEnabled),
        IdleStrategySupplier.ofDefault(),
        new ActorClockConfiguration(false),
        new SimpleMeterRegistry());
  }

  private PhysicalTenantResolver tenantResolver() {
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.system.actor-pool.enabled", "true")
            .withProperty(
                "camunda.physical-tenants."
                    + TENANT_A
                    + ".data.secondary-storage.elasticsearch.index-prefix",
                TENANT_A)
            .withProperty(
                "camunda.physical-tenants." + TENANT_A + ".security.authorizations.enabled",
                "false")
            .withProperty(
                "camunda.physical-tenants."
                    + TENANT_B
                    + ".data.secondary-storage.elasticsearch.index-prefix",
                TENANT_B)
            .withProperty(
                "camunda.physical-tenants." + TENANT_B + ".security.authorizations.enabled",
                "false");
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
    final var rootConfig = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(rootConfig));
    return PhysicalTenantResolver.of(environment, rootConfig);
  }

  private ActorPoolSizing sizing() {
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setNodeId(0);
    brokerCfg.getCluster().setClusterSize(1);
    brokerCfg.getCluster().setReplicationFactor(1);
    brokerCfg.getCluster().setPartitionsCount(1);
    return new ActorPoolSizing(
        brokerCfg,
        new ResolvedDataDirectory(dataDirectory.toString()),
        Map.of(TENANT_A, 1, TENANT_B, 1));
  }

  @SuppressWarnings("unchecked")
  private static ObjectProvider<ActorPoolSizing> providerOf(final ActorPoolSizing sizing) {
    final ObjectProvider<ActorPoolSizing> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(sizing);
    return provider;
  }

  private static Thread submitAndAwaitThread(final ActorSchedulingService service)
      throws Exception {
    final var thread = new CompletableFuture<Thread>();
    service.submitActor(
        new Actor() {
          @Override
          protected void onActorStarted() {
            thread.complete(Thread.currentThread());
          }
        });
    return thread.get(10, TimeUnit.SECONDS);
  }

  private static CurrentClusterConfiguration topologyWithLocalReplicaFor(
      final String tenantA, final String tenantB) {
    final var partition = PartitionState.active(1, DynamicPartitionConfig.init());
    return CurrentClusterConfiguration.init()
        .initPartitionGroup(tenantA)
        .updatePartitionGroupConfig(
            tenantA,
            group ->
                group.addMember(
                    LOCAL_MEMBER, BrokerPartitionState.initialize(Map.of(1, partition))))
        .initPartitionGroup(tenantB)
        .updatePartitionGroupConfig(
            tenantB,
            group ->
                group.addMember(
                    LOCAL_MEMBER, BrokerPartitionState.initialize(Map.of(1, partition))));
  }

  private static double usedCounter(final SimpleMeterRegistry registry, final String tenantId) {
    final var counter =
        registry
            .find(CpuBudgetMetricsDoc.USED.getName())
            .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), tenantId)
            .functionCounter();
    return counter == null ? 0.0 : counter.count();
  }

  private static double periodsCounter(final SimpleMeterRegistry registry, final String tenantId) {
    final var counter =
        registry
            .find(CpuBudgetMetricsDoc.PERIODS.getName())
            .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), tenantId)
            .functionCounter();
    return counter == null ? 0.0 : counter.count();
  }
}
