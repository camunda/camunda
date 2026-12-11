/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.RaftServer.Role;
import io.camunda.configuration.cluster.Zone;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.log.RaftClusterMetadataStore;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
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
                  cluster.brokers().values().stream().map(MetaStoreOnZonesIT::role).toList();
              assertThat(roles).containsOnlyOnce(Role.LEADER);
              assertThat(roles).filteredOn(Role.FOLLOWER::equals).hasSize(3);
              assertThat(roles).filteredOn(Role.PASSIVE::equals).hasSize(2);
            });
    final var passive =
        cluster.brokers().values().stream()
            .filter(broker -> role(broker) == Role.PASSIVE)
            .findFirst()
            .orElseThrow();

    // when the passive member of one zone writes
    final var store = store(passive);
    createNamespace(store);
    store.put(KEY, VALUE).join(60, TimeUnit.SECONDS);

    // then every broker of both zones reads it from its own replica
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                Awaitility.await("broker %s applied the write".formatted(broker.nodeId()))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(
                        () ->
                            assertThat(store(broker).get(KEY).join(5, TimeUnit.SECONDS))
                                .hasValueSatisfying(
                                    value -> assertThat(value.current()).isEqualTo(VALUE))));
  }

  private static Role role(final TestStandaloneBroker broker) {
    return broker
        .bean(Broker.class)
        .getBrokerContext()
        .getSystemPartition()
        .raftPartition()
        .getRole();
  }

  private static RaftClusterMetadataStore store(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getMetaStore().store();
  }

  /** A write right after the start can time out before the broker knows the leader: look again. */
  private static void createNamespace(final RaftClusterMetadataStore store) {
    Awaitility.await("the replica of the broker has the namespace")
        .atMost(Duration.ofSeconds(60))
        .until(
            () -> {
              if (!store.exists(CONFIG).join(5, TimeUnit.SECONDS)) {
                try {
                  store.createNamespace(CONFIG).join(10, TimeUnit.SECONDS);
                } catch (final Exception e) {
                  // a timeout, or a namespace that another attempt created
                }
              }
              return store.exists(CONFIG).join(5, TimeUnit.SECONDS);
            });
  }
}
