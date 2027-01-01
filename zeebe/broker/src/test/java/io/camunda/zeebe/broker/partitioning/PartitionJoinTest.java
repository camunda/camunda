/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static io.camunda.zeebe.broker.test.EmbeddedBrokerRule.assignSocketAddresses;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.system.SystemContext;
import io.camunda.zeebe.broker.system.SystemContextTestFactory;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.test.TestActorSchedulerFactory;
import io.camunda.zeebe.broker.test.TestBrokerClientFactory;
import io.camunda.zeebe.broker.test.TestClusterFactory;
import io.camunda.zeebe.dynamic.config.state.DynamicPartitionConfig;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.assertj.core.api.Assertions;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(120)
final class PartitionJoinTest {
  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  @Test
  void canJoinPartition(@TempDir final Path tmp) {
    // given
    @SuppressWarnings("resource")
    final var existingBroker =
        buildBroker(
            tmp.resolve("broker-0"),
            brokerCfg -> {
              final var clusterCfg = brokerCfg.getCluster();

              clusterCfg.setClusterSize(1);
              clusterCfg.setNodeId(0);
              clusterCfg.setPartitionsCount(2);
              clusterCfg.setReplicationFactor(1);
            });

    final var initialContactPoint =
        existingBroker.getConfig().getNetwork().getInternalApi().getAdvertisedAddress();

    @SuppressWarnings("resource")
    final var joiningBroker =
        buildBroker(
            tmp.resolve("broker-1"),
            brokerCfg -> {
              final var clusterCfg = brokerCfg.getCluster();

              // Joining broker knows about existing broker
              clusterCfg.setInitialContactPoints(
                  List.of(initialContactPoint.getHostName() + ":" + initialContactPoint.getPort()));

              // Static configuration initially results in a broker with only 1 partition
              clusterCfg.setClusterSize(1);
              clusterCfg.setNodeId(1);
              clusterCfg.setPartitionsCount(2);
              clusterCfg.setReplicationFactor(1);
            });

    // when
    try (final var existing = existingBroker.start().join();
        final var joining = joiningBroker.start().join()) {
      Awaitility.await("Joining broker knows about existing broker")
          .pollDelay(Duration.ofSeconds(1))
          .pollInterval(Duration.ofMillis(500))
          .until(
              () ->
                  joining
                      .getBrokerContext()
                      .getClusterServices()
                      .getMembershipService()
                      .getMembers(),
              members -> members.size() == 2);

      final var partitionManager =
          (PartitionManagerImpl) joining.getBrokerContext().getPartitionManager();

      // then — the member joins as a learner...
      Assertions.assertThat(
              partitionManager.join(
                  1,
                  Map.of(MemberId.from("0"), 2, MemberId.from("1"), 1),
                  DynamicPartitionConfig.init(),
                  true))
          .succeedsWithin(Duration.ofSeconds(10));

      // ... and can be promoted to a voting member once the leader's catch-up gate accepts. The
      // promotion fails fast while the leader has not observed the member's log position yet, so
      // it is retried like the configuration change appliers retry it.
      Awaitility.await("Member is promoted to a voting member")
          .pollInterval(Duration.ofMillis(500))
          .untilAsserted(
              () ->
                  Assertions.assertThat(partitionManager.promote(1))
                      .succeedsWithin(Duration.ofSeconds(10)));
    }
  }

  Broker buildBroker(final Path tmp, final Consumer<BrokerCfg> configure) {
    final var brokerCfg = new BrokerCfg();
    assignSocketAddresses(brokerCfg);
    configure.accept(brokerCfg);
    brokerCfg.init(tmp.toAbsolutePath().toString());
    final var atomixCluster = TestClusterFactory.createAtomixCluster(brokerCfg, meterRegistry);
    final var clusterGossiper = TestClusterFactory.createClusterGossiper(atomixCluster);
    final var actorScheduler = TestActorSchedulerFactory.ofBrokerConfig(brokerCfg);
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
            EngineSecurityConfigurations.defaultConfig(),
            null,
            null,
            null,
            (OidcClaimsProvider) (jwtClaims, tokenValue) -> jwtClaims,
            null,
            null,
            NodeIdProvider.staticProvider(brokerCfg.getCluster().getNodeId()),
            PhysicalTenantIds.DEFAULT);

    return new Broker(systemContext, new SpringBrokerBridge(), List.of());
  }
}
