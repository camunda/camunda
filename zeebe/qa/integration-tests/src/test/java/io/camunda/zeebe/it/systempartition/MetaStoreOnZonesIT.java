/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import static io.camunda.zeebe.it.systempartition.SystemPartitionBrokers.createNamespace;
import static io.camunda.zeebe.it.systempartition.SystemPartitionBrokers.metaStore;
import static io.camunda.zeebe.it.systempartition.SystemPartitionBrokers.systemPartitionRole;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.RaftServer.Role;
import io.camunda.configuration.cluster.Zone;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The meta store on a cluster of two zones with three brokers each. In each zone the brokers with
 * the lowest node ids vote and the last one is a passive member, so there are more brokers than
 * voters in every zone.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class MetaStoreOnZonesIT {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreKey KEY = StoreKey.of(CONFIG, "a");
  private static final StoreValue VALUE = StoreValue.of(new byte[] {1});

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(6)
          .withPartitionsCount(2)
          .withReplicationFactor(4)
          .withEmbeddedGateway(true)
          .multiZone(List.of(new Zone("zoneA", 3, 2, 1000), new Zone("zoneB", 3, 2, 500)))
          .withBrokerConfig(
              broker ->
                  broker.withClusterConfig(config -> config.getSystemPartition().setEnabled(true)))
          .build();

  @Test
  void shouldApplyAWriteOfAPassiveMemberOnEveryBrokerOfBothZones() {
    // given a leader, voters in both zones and a passive member in each
    cluster.awaitHealthyTopology();
    Awaitility.await("the system partition has one leader and four voters")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () -> {
              final var roles =
                  cluster.brokers().values().stream()
                      .map(SystemPartitionBrokers::systemPartitionRole)
                      .toList();
              assertThat(roles).containsOnlyOnce(Role.LEADER);
              assertThat(roles).filteredOn(Role.FOLLOWER::equals).hasSize(3);
              assertThat(roles).filteredOn(Role.PASSIVE::equals).hasSize(2);
            });
    final var passive =
        cluster.brokers().values().stream()
            .filter(broker -> systemPartitionRole(broker) == Role.PASSIVE)
            .findFirst()
            .orElseThrow();

    // when the passive member of one zone writes
    createNamespace(passive, CONFIG);
    metaStore(passive).store().put(KEY, VALUE).join(60, TimeUnit.SECONDS);

    // then every broker of both zones reads it from its own replica
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                Awaitility.await("broker %s applied the write".formatted(broker.nodeId()))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(
                        () -> {
                          // a replica that lags has no namespace yet, and a read then throws
                          assertThat(
                                  metaStore(broker)
                                      .namespaces()
                                      .exists(CONFIG)
                                      .join(5, TimeUnit.SECONDS))
                              .isTrue();
                          assertThat(metaStore(broker).store().get(KEY).join(5, TimeUnit.SECONDS))
                              .hasValueSatisfying(
                                  value -> assertThat(value.current()).isEqualTo(VALUE));
                        }));
  }
}
