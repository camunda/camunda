/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.zeebe.broker.test.EmbeddedBrokerRule.assignSocketAddresses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import io.atomix.cluster.AtomixCluster;
import io.atomix.utils.concurrent.AtomixThread;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.repo.ExporterRepository;
import io.camunda.zeebe.broker.exporter.util.ControlledTestExporter;
import io.camunda.zeebe.broker.exporter.util.TestExporterFactory;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers.TenantScheduler;
import io.camunda.zeebe.broker.system.CpuAllocationConfiguration;
import io.camunda.zeebe.broker.system.PhysicalTenantContext;
import io.camunda.zeebe.broker.system.SystemContext;
import io.camunda.zeebe.broker.system.SystemContextTestFactory;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.broker.system.configuration.RaftCfg.FlushConfig;
import io.camunda.zeebe.broker.test.TestActorSchedulerFactory;
import io.camunda.zeebe.broker.test.TestBrokerClientFactory;
import io.camunda.zeebe.broker.test.TestClusterFactory;
import io.camunda.zeebe.broker.test.TestEngineFactory;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.ActorScheduler.DefaultActorThreadFactory;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.cpu.CpuBudgetMetricsDoc;
import io.camunda.zeebe.util.FeatureFlags;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

final class PhysicalTenantPartitionManagerIT {

  private static final MeterRegistry METER_REGISTRY = new SimpleMeterRegistry();

  @Test
  void shouldStartOnePartitionManagerPerConfiguredPhysicalTenant(@TempDir final Path tmp) {
    // given — single-node broker configured with an extra physical tenant
    try (final var broker =
        buildBroker(
            tmp,
            () -> Set.of(PartitionManagerImpl.DEFAULT_GROUP_NAME, "tenant2"),
            brokerCfg -> {
              final var clusterCfg = brokerCfg.getCluster();
              clusterCfg.setClusterSize(1);
              clusterCfg.setNodeId(0);
              clusterCfg.setPartitionsCount(1);
              clusterCfg.setReplicationFactor(1);
            })) {
      // when — the broker starts up
      broker.start().join();

      // then — both physical tenants laid down their partition directories on disk
      final var defaultPartitionDir = tmp.resolve("data/default/partitions/1");
      final var secondaryPartitionDir = tmp.resolve("data/tenant2/partitions/1");
      assertThat(defaultPartitionDir)
          .as("default physical tenant's partition 1 directory")
          .isNotEmptyDirectory();
      assertThat(secondaryPartitionDir).as("tenant2's partition 1 directory").isNotEmptyDirectory();

      // and — the default tenant's partition manager is reachable via the single-manager shortcut
      assertThat(broker.getBrokerContext().getPartitionManager())
          .as("default partition manager exposed on BrokerContext")
          .isNotNull();
    }
  }

  @Test
  void shouldEnforceUnscaledBudgetsAndReportOvercommitAcrossRestart(@TempDir final Path tmp)
      throws Exception {
    startAndVerifyOvercommittedBroker(tmp);
    startAndVerifyOvercommittedBroker(tmp);
  }

  private void startAndVerifyOvercommittedBroker(final Path tmp) throws Exception {
    // Leave one usable CPU regardless of the host running the test.
    final double reserved = 1.0 - 1.0 / Runtime.getRuntime().availableProcessors();
    final var cfg = new BrokerCfg();
    assignSocketAddresses(cfg);
    cfg.getCluster().setClusterSize(1);
    cfg.getCluster().setPartitionsCount(1);
    cfg.getCluster().setReplicationFactor(1);
    // delayed flushing creates the second Raft thread context, so both Raft threads are checked
    cfg.getCluster().getRaft().setFlush(new FlushConfig(true, Duration.ofMillis(10)));
    cfg.setExporters(Map.of(TestExporterFactory.EXPORTER_ID, new ExporterCfg()));
    cfg.init(tmp.toAbsolutePath().toString());

    final var groupParent = new ThreadGroup("tenants");
    final var exporterContexts =
        Map.of(
            DEFAULT_PHYSICAL_TENANT_ID,
            new CompletableFuture<Context>(),
            "tenant2",
            new CompletableFuture<Context>());
    final var tenants = exporterContexts.keySet();
    final var meterRegistry = new SimpleMeterRegistry();
    final var cluster = TestClusterFactory.createAtomixCluster(cfg, meterRegistry);
    try (final var gossiper = TestClusterFactory.createClusterGossiper(cluster);
        final var scheduler = TestActorSchedulerFactory.ofBrokerConfig(cfg);
        final var client = TestBrokerClientFactory.createBrokerClient(cluster, scheduler);
        final var pools =
            spy(
                PhysicalTenantActorSchedulers.dedicated(
                    id -> {
                      final var group = new ThreadGroup(groupParent, id);
                      final var pool =
                          ActorScheduler.newActorScheduler()
                              .setSchedulerName(id)
                              .setActorThreadFactory(new DefaultActorThreadFactory(id + "-", group))
                              .setCpuBoundActorThreadCount(1)
                              .setIoBoundActorThreadCount(1)
                              .build();
                      return new TenantScheduler(pool, group, 2);
                    }))) {
      final var tenantContext =
          new PhysicalTenantContext(
              EngineSecurityConfigurations.unauthenticatedAndUnauthorized(),
              null,
              FeatureFlags.createDefaultForTests(),
              cfg,
              exporterRepository(exporterContexts.get("tenant2")),
              new SecretStoreRegistry(Map.of()),
              TestEngineFactory.create(),
              0.01,
              FanoutFactories.NOT_CONNECTED);
      final var context =
          new SystemContext(
              SystemContext.DEFAULT_SHUTDOWN_TIMEOUT,
              cfg,
              scheduler,
              pools,
              cluster,
              gossiper,
              client,
              meterRegistry,
              OpenTelemetry.noop(),
              Map.of(
                  DEFAULT_PHYSICAL_TENANT_ID,
                  new PhysicalTenantContext(
                      EngineSecurityConfigurations.unauthenticatedAndUnauthorized(),
                      null,
                      FeatureFlags.createDefaultForTests(),
                      cfg,
                      exporterRepository(exporterContexts.get(DEFAULT_PHYSICAL_TENANT_ID)),
                      new SecretStoreRegistry(Map.of()),
                      TestEngineFactory.create(),
                      2.0,
                      FanoutFactories.NOT_CONNECTED),
                  "tenant2",
                  tenantContext),
              ignored -> null,
              null,
              ignored -> null,
              ignored -> (jwtClaims, tokenValue) -> jwtClaims,
              null,
              Map.of(),
              NodeIdProvider.staticProvider(cfg.getCluster().getNodeId()),
              () -> tenants,
              CpuAllocationConfiguration.enabled(Duration.ofMillis(100), reserved));

      try (final var broker = new Broker(context, new SpringBrokerBridge(), List.of())) {
        broker.start().get(30, TimeUnit.SECONDS);
        final var listener = ArgumentCaptor.forClass(PhysicalTenantCpuAccounting.class);
        verify(pools).setPoolListener(listener.capture());
        final var accounting = listener.getValue();
        await()
            .untilAsserted(
                () -> {
                  for (final var tenant : tenants) {
                    assertThat(accounting.usage(tenant)).isPresent();
                  }
                });

        // Submit from the test thread so an ungated worker cannot inherit the tenant's group.
        for (final var tenant : tenants) {
          final var exporter = exporterContexts.get(tenant).get(30, TimeUnit.SECONDS);
          final var executor = exporter.createScheduledExecutor(1, null, null);
          try {
            final var workerGroup = executor.submit(() -> Thread.currentThread().getThreadGroup());
            assertThat(workerGroup.get(10, TimeUnit.SECONDS))
                .as("exporter worker group for %s", tenant)
                .isSameAs(pools.threadGroupOf(tenant).orElseThrow());
          } finally {
            executor.shutdownNow();
          }
        }
        assertThat(meterRegistry.get(BrokerCpuMetricsDoc.ALLOCATED.getName()).gauge().value())
            .isEqualTo(2.01);
        assertThat(meterRegistry.get(BrokerCpuMetricsDoc.OVERCOMMITTED.getName()).gauge().value())
            .isOne();

        final var childGroup = new CompletableFuture<ThreadGroup>();
        final var actor =
            new Actor() {
              @Override
              protected void onActorStarted() {
                Thread.ofPlatform()
                    .start(
                        () -> {
                          burnCpu(Duration.ofMillis(200));
                          childGroup.complete(Thread.currentThread().getThreadGroup());
                        });
                burnCpu(Duration.ofMillis(200));
              }
            };
        pools.schedulingService("tenant2").submitActor(actor, SchedulingHints.cpuBound());
        try {
          await()
              .atMost(Duration.ofSeconds(10))
              .pollInterval(Duration.ofMillis(10))
              .untilAsserted(
                  () ->
                      assertThat(accounting.usage("tenant2"))
                          .hasValueSatisfying(usage -> assertThat(usage.debtNanos()).isPositive()));
          assertThat(readBudgetExhausted(pools, "tenant2"))
              .succeedsWithin(Duration.ofSeconds(5))
              .isEqualTo(true);
          assertThat(readBudgetExhausted(pools, DEFAULT_PHYSICAL_TENANT_ID))
              .succeedsWithin(Duration.ofSeconds(5))
              .isEqualTo(false);

          for (final var tenant : tenants) {
            assertRaftRunsWithExhaustedBudget(pools.activePool(tenant).orElseThrow());
          }
          assertThat(childGroup.get(10, TimeUnit.SECONDS))
              .isSameAs(pools.threadGroupOf("tenant2").orElseThrow());
          assertThat(accounting.usage("not-a-tenant")).isEmpty();

          final String tenantTag = PartitionKeyNames.PHYSICAL_TENANT.asString();
          await()
              .atMost(Duration.ofSeconds(10))
              .pollInterval(Duration.ofMillis(10))
              .untilAsserted(
                  () -> {
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.LIMIT.getName())
                                .tag(tenantTag, "tenant2")
                                .gauge()
                                .value())
                        .isEqualTo(0.01);
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.LIMIT.getName())
                                .tag(tenantTag, DEFAULT_PHYSICAL_TENANT_ID)
                                .gauge()
                                .value())
                        .isEqualTo(2.0);
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.USED.getName())
                                .tag(tenantTag, "tenant2")
                                .functionCounter()
                                .count())
                        .isPositive();
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.DEBT.getName())
                                .tag(tenantTag, "tenant2")
                                .functionCounter()
                                .count())
                        .isPositive();
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.BLOCKED.getName())
                                .tag(tenantTag, "tenant2")
                                .functionCounter()
                                .count())
                        .isPositive();
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.BLOCKED_PERIODS.getName())
                                .tag(tenantTag, "tenant2")
                                .functionCounter()
                                .count())
                        .isPositive();
                    assertThat(
                            meterRegistry
                                .get(CpuBudgetMetricsDoc.PERIODS.getName())
                                .tag(tenantTag, "tenant2")
                                .functionCounter()
                                .count())
                        .isPositive();
                  });
        } finally {
          actor.closeAsync().get(10, TimeUnit.SECONDS);
        }
      }
      for (final var doc : CpuBudgetMetricsDoc.values()) {
        assertThat(meterRegistry.find(doc.getName()).meters()).isEmpty();
      }
    } finally {
      cluster.stop().join();
    }
  }

  private static ExporterRepository exporterRepository(final CompletableFuture<Context> context) {
    final var factory =
        new TestExporterFactory() {
          @Override
          public ControlledTestExporter newInstance() {
            return new ControlledTestExporter().onConfigure(context::complete);
          }
        };
    return new ExporterRepository(List.of(new ExporterDescriptor(factory.exporterId(), factory)));
  }

  private static void assertRaftRunsWithExhaustedBudget(final TenantScheduler pool)
      throws Exception {
    final var threads =
        Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> thread.getThreadGroup() == pool.threadGroup())
            .filter(AtomixThread.class::isInstance)
            .map(AtomixThread.class::cast)
            .toList();
    final var server = raftThread(threads, "raft-server-");
    final var flusher = raftThread(threads, "raft-log-");

    final var gate = pool.scheduler().cpuBudgetGate();
    // Hold the gate monitor so the sampler cannot refill the budget while the tasks run.
    synchronized (gate) {
      final var wasExhausted = gate.isExhausted();
      gate.setExhausted(true);
      try {
        final var serverTask =
            CompletableFuture.supplyAsync(Thread::currentThread, server.getContext());
        final var flushTask = new CompletableFuture<Thread>();
        flusher
            .getContext()
            .schedule(Duration.ZERO, () -> flushTask.complete(Thread.currentThread()));

        assertThat(serverTask.get(5, TimeUnit.SECONDS)).isSameAs(server);
        assertThat(flushTask.get(5, TimeUnit.SECONDS)).isSameAs(flusher);
        assertThat(gate.isExhausted()).isTrue();
      } finally {
        gate.setExhausted(wasExhausted);
      }
    }
  }

  private static AtomixThread raftThread(final List<AtomixThread> threads, final String prefix) {
    return threads.stream()
        .filter(thread -> thread.getName().startsWith(prefix))
        .findFirst()
        .orElseThrow(() -> new AssertionError("Missing " + prefix + " thread in " + threads));
  }

  private static CompletableFuture<Boolean> readBudgetExhausted(
      final PhysicalTenantActorSchedulers pools, final String tenant) {
    final var exhausted = new CompletableFuture<Boolean>();
    pools
        .schedulingService(tenant)
        .submitActor(
            new Actor() {
              @Override
              protected boolean pausesWhenCpuBudgetExhausted() {
                return false;
              }

              @Override
              protected void onActorStarted() {
                exhausted.complete(actor.isCpuBudgetExhausted());
                actor.close();
              }
            });
    return exhausted;
  }

  private static void burnCpu(final Duration duration) {
    final var bean = ManagementFactory.getThreadMXBean();
    final long target = bean.getCurrentThreadCpuTime() + duration.toNanos();
    while (bean.getCurrentThreadCpuTime() < target) {
      Thread.onSpinWait();
    }
  }

  @Test
  void shouldFailToBootWhenNonDefaultPhysicalTenantHasInvalidConfiguration(
      @TempDir final Path tmp) {
    // given — a non-default physical tenant with its own BrokerCfg carrying an invalid snapshot
    // period, which SystemContext.validateConfiguration() must catch during construction, before
    // the broker ever starts
    final var rootCfg = new BrokerCfg();
    assignSocketAddresses(rootCfg);
    rootCfg.getCluster().setClusterSize(1);
    rootCfg.getCluster().setNodeId(0);
    rootCfg.getCluster().setPartitionsCount(1);
    rootCfg.getCluster().setReplicationFactor(1);
    rootCfg.init(tmp.toAbsolutePath().toString());

    final var tenant2Cfg = new BrokerCfg();
    assignSocketAddresses(tenant2Cfg);
    tenant2Cfg.getCluster().setClusterSize(1);
    tenant2Cfg.getCluster().setNodeId(0);
    tenant2Cfg.getCluster().setPartitionsCount(1);
    tenant2Cfg.getCluster().setReplicationFactor(1);
    tenant2Cfg.getData().setSnapshotPeriod(Duration.ofSeconds(1));
    tenant2Cfg.init(tmp.toAbsolutePath().toString());

    // when / then — the guardrail must hold through the same construction sequence the real boot
    // path uses (SystemContext followed by the Broker that wraps it and would otherwise start()),
    // not merely the SystemContext seam in isolation.
    assertThatThrownBy(
            () -> {
              final var actorScheduler = TestActorSchedulerFactory.ofBrokerConfig(rootCfg);
              AtomixCluster atomixCluster = null;
              ClusterGossiper clusterGossiper = null;
              BrokerClient brokerClient = null;
              try {
                atomixCluster = TestClusterFactory.createAtomixCluster(rootCfg, METER_REGISTRY);
                clusterGossiper = TestClusterFactory.createClusterGossiper(atomixCluster);
                brokerClient =
                    TestBrokerClientFactory.createBrokerClient(atomixCluster, actorScheduler);
                final var systemContext =
                    SystemContextTestFactory.multiTenant(
                        SystemContext.DEFAULT_SHUTDOWN_TIMEOUT,
                        rootCfg,
                        Map.of(
                            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
                            rootCfg,
                            "tenant2",
                            tenant2Cfg),
                        actorScheduler,
                        atomixCluster,
                        clusterGossiper,
                        brokerClient,
                        new SimpleMeterRegistry(),
                        EngineSecurityConfigurations.unauthenticatedAndUnauthorized(),
                        null,
                        null,
                        null,
                        (OidcClaimsProvider) (jwtClaims, tokenValue) -> jwtClaims,
                        null,
                        null,
                        NodeIdProvider.staticProvider(rootCfg.getCluster().getNodeId()),
                        () -> Set.of(PartitionManagerImpl.DEFAULT_GROUP_NAME, "tenant2"));
                try (final var broker =
                    new Broker(systemContext, new SpringBrokerBridge(), List.of())) {
                  broker.start().join();
                }
              } finally {
                if (brokerClient != null) {
                  brokerClient.close();
                }
                if (clusterGossiper != null) {
                  clusterGossiper.close();
                }
                if (atomixCluster != null) {
                  atomixCluster.stop().join();
                }
                actorScheduler.close();
              }
            })
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Snapshot period PT1S needs to be larger")
        .hasMessageContaining("physical tenant 'tenant2'");
  }

  private static Broker buildBroker(
      final Path tmp,
      final PhysicalTenantIds physicalTenantIds,
      final Consumer<BrokerCfg> configure) {
    final var brokerCfg = new BrokerCfg();
    assignSocketAddresses(brokerCfg);
    configure.accept(brokerCfg);
    brokerCfg.init(tmp.toAbsolutePath().toString());
    final var actorScheduler = TestActorSchedulerFactory.ofBrokerConfig(brokerCfg);
    final var atomixCluster = TestClusterFactory.createAtomixCluster(brokerCfg, METER_REGISTRY);
    final var clusterGossiper = TestClusterFactory.createClusterGossiper(atomixCluster);
    final var brokerClient =
        TestBrokerClientFactory.createBrokerClient(atomixCluster, actorScheduler);
    final var systemContext =
        SystemContextTestFactory.singleTenant(
            SystemContext.DEFAULT_SHUTDOWN_TIMEOUT,
            brokerCfg,
            null,
            actorScheduler,
            atomixCluster,
            clusterGossiper,
            brokerClient,
            new SimpleMeterRegistry(),
            EngineSecurityConfigurations.unauthenticatedAndUnauthorized(),
            null,
            null,
            null,
            (OidcClaimsProvider) (jwtClaims, tokenValue) -> jwtClaims,
            null,
            null,
            NodeIdProvider.staticProvider(brokerCfg.getCluster().getNodeId()),
            physicalTenantIds);

    return new Broker(systemContext, new SpringBrokerBridge(), List.of());
  }
}
