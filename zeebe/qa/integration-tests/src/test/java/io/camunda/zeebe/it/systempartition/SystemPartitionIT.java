/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.HealthMetricsDoc;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestHealthProbe;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.util.health.HealthStatus;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@ZeebeIntegration
// A broker waits for its startup without a timeout, for example while it waits for the cluster
// configuration of brokers that are down, so a test that cannot start one fails instead of hanging.
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class SystemPartitionIT {
  private static final int BROKERS_COUNT = 4;
  // without zones, the voters are the largest odd number not above the replication factor
  private static final int REPLICATION_FACTOR = 3;

  // No data partition is replicated on every broker as the system partition is, and the system
  // partition has more members than voters: brokers 0 to 2 vote, broker 3 is a passive member.
  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(BROKERS_COUNT)
          .withPartitionsCount(BROKERS_COUNT)
          .withReplicationFactor(REPLICATION_FACTOR)
          .withEmbeddedGateway(true)
          .withBrokerConfig(
              broker ->
                  broker.withClusterConfig(config -> config.getSystemPartition().setEnabled(true)))
          .build();

  @Test
  void shouldElectLeaderWithEveryBrokerAsMember() {
    // when
    awaitSystemPartitionLeader();

    // then
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                assertThat(systemPartition(broker).getServer().getMembers())
                    .as("members of the system partition on broker %s", broker.nodeId())
                    .extracting(RaftMember::memberId, RaftMember::getType)
                    .containsExactlyInAnyOrder(
                        tuple(MemberId.from("0"), RaftMember.Type.ACTIVE),
                        tuple(MemberId.from("1"), RaftMember.Type.ACTIVE),
                        tuple(MemberId.from("2"), RaftMember.Type.ACTIVE),
                        tuple(MemberId.from("3"), RaftMember.Type.PASSIVE)));
  }

  @Test
  void shouldHaveTheConfigurationEntryOfTheFirstLeaderOnEveryBroker() {
    // when
    awaitSystemPartitionLeader();

    // then a probe of any broker can see that the system partition exists
    Awaitility.await("every replica has a configuration entry in its log")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                cluster
                    .brokers()
                    .values()
                    .forEach(
                        broker ->
                            assertThat(configurationEntries(broker))
                                .as("configuration entries on broker %s", broker.nodeId())
                                .isEqualTo(1)));
  }

  @Test
  void shouldKeepSystemPartitionApartFromTheDataPartitions() {
    // when
    awaitSystemPartitionLeader();

    // then
    cluster.awaitHealthyTopology();
    cluster
        .brokers()
        .values()
        .forEach(
            broker -> {
              assertThat(systemPartitionDirectory(broker)).isNotEmptyDirectory();
              assertThat(systemPartition(broker).id()).isEqualTo(SystemPartition.PARTITION_ID);
            });
  }

  @Test
  void shouldReportSystemPartitionInTheHealthOfEveryBroker() {
    // when
    awaitSystemPartitionLeader();
    cluster.awaitHealthyTopology();

    // then
    final var systemPartitionName = ZeebePartition.componentName(SystemPartition.PARTITION_ID);
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                Awaitility.await("broker %s is healthy".formatted(broker.nodeId()))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(
                        () -> {
                          final var healthCheckService = healthCheckService(broker);
                          assertThat(healthCheckService.isBrokerReady()).isTrue();
                          assertThat(healthCheckService.isBrokerHealthy()).isTrue();
                          assertThat(systemPartitionHealthMetric(broker)).isEqualTo(1);
                          assertThat(healthCheckService.getHealthReport().children())
                              .hasEntrySatisfying(
                                  systemPartitionName,
                                  report -> {
                                    assertThat(report.getStatus()).isEqualTo(HealthStatus.HEALTHY);
                                    assertThat(report.children())
                                        .containsOnlyKeys(
                                            systemPartition(broker).componentName(), "MetaStore");
                                  });
                        }));
  }

  @Test
  void shouldElectLeaderAgainAfterRestartOfAllBrokers() {
    // given
    awaitSystemPartitionLeader();
    final var membersBeforeRestart = membersByBroker();

    // when
    cluster.shutdown();
    cluster.start().awaitCompleteTopology();

    // then
    awaitSystemPartitionLeader();
    assertThat(membersByBroker()).isEqualTo(membersBeforeRestart);
  }

  @Test
  void shouldStartBrokerWhileTheOtherMembersAreDown() {
    // given a cluster that formed once and is down, so that a broker restarts from the cluster
    // configuration it persisted instead of waiting for the other brokers to share theirs
    awaitSystemPartitionLeader();
    cluster.shutdown();
    final var broker = cluster.brokers().get(MemberId.from("0"));

    // when - not ready, as the data partitions of the broker have no quorum either
    broker.start().await(TestHealthProbe.STARTED);

    // then the replica runs without a leader, as there is no quorum
    assertThat(systemPartition(broker).getRole()).isIn(Role.FOLLOWER, Role.CANDIDATE);
  }

  @Test
  void shouldNotRunSystemPartitionWhenDisabled() {
    // given
    try (final var broker = new TestStandaloneBroker()) {
      // when
      broker.start().await(TestHealthProbe.READY);

      // then
      assertThat(broker.bean(Broker.class).getBrokerContext().getSystemPartition()).isNull();
      assertThat(systemPartitionDirectory(broker).getParent().getParent()).doesNotExist();
    }
  }

  private void awaitSystemPartitionLeader() {
    Awaitility.await("the system partition has one leader, the other voters follow it")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(cluster.brokers().values())
                    .extracting(broker -> systemPartition(broker).getRole())
                    .containsExactlyInAnyOrder(
                        Role.LEADER, Role.FOLLOWER, Role.FOLLOWER, Role.PASSIVE));
  }

  private static long configurationEntries(final TestStandaloneBroker broker) {
    try (final var reader = systemPartition(broker).getServer().openUncommittedReader()) {
      long count = 0;
      while (reader.hasNext()) {
        if (reader.next().entry() instanceof ConfigurationEntry) {
          count++;
        }
      }
      return count;
    }
  }

  private Map<MemberId, Map<MemberId, RaftMember.Type>> membersByBroker() {
    return cluster.brokers().entrySet().stream()
        .collect(
            Collectors.toMap(
                Map.Entry::getKey,
                entry ->
                    systemPartition(entry.getValue()).getServer().getMembers().stream()
                        .collect(Collectors.toMap(RaftMember::memberId, RaftMember::getType))));
  }

  private static RaftPartition systemPartition(final TestStandaloneBroker broker) {
    final var systemPartition = broker.bean(Broker.class).getBrokerContext().getSystemPartition();
    assertThat(systemPartition).as("system partition of broker %s", broker.nodeId()).isNotNull();
    return systemPartition.raftPartition();
  }

  private static BrokerHealthCheckService healthCheckService(final TestStandaloneBroker broker) {
    return broker.bean(SpringBrokerBridge.class).getBrokerHealthCheckService().orElseThrow();
  }

  private static double systemPartitionHealthMetric(final TestStandaloneBroker broker) {
    return broker
        .bean(MeterRegistry.class)
        .get(HealthMetricsDoc.HEALTH.getName())
        .tag("physicalTenant", SystemPartition.PARTITION_ID.group())
        .tag("partition", String.valueOf(SystemPartition.PARTITION_ID.number()))
        .gauge()
        .value();
  }

  private static Path systemPartitionDirectory(final TestStandaloneBroker broker) {
    final var dataDirectory = broker.bean(BrokerBasedProperties.class).getData().getDirectory();
    return Path.of(dataDirectory)
        .resolve(SystemPartition.PARTITION_ID.group())
        .resolve("partitions")
        .resolve(String.valueOf(SystemPartition.PARTITION_ID.number()));
  }
}
