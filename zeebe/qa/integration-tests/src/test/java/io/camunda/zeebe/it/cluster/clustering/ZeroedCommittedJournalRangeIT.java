/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.PartitionBrokerHealth;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Reproduces https://github.com/camunda/camunda/issues/69499: committed entries of a follower's
 * journal segment read back as zeros while the broker keeps the segment mapped, as after a lost
 * writeback.
 */
@ZeebeIntegration
final class ZeroedCommittedJournalRangeIT {
  private static final int PARTITION_ID = 1;

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withEmbeddedGateway(true)
          .withBrokersCount(3)
          .withPartitionsCount(1)
          .withReplicationFactor(3)
          .build();

  @AutoClose private CamundaClient client;

  @BeforeEach
  void setup() {
    client = cluster.newClientBuilder().build();
  }

  @Test
  void shouldReportPartitionAsNotHealthyWhenReplayReachesZeroedCommittedRange() throws IOException {
    // given - a follower whose replay is paused, so that it has not yet read what is zeroed below
    final var leader = cluster.leaderForPartition(PARTITION_ID);
    final var follower =
        cluster.brokers().values().stream().filter(b -> b != leader).findFirst().orElseThrow();
    final var leaderPartitions = PartitionsActuator.of(leader);
    final var followerPartitions = PartitionsActuator.of(follower);

    publishMessages(10);
    awaitFollowerReplayedEverything(leaderPartitions, followerPartitions);
    followerPartitions.pauseProcessing();

    final var segment = onlySegmentOf(follower);
    final long zeroedFrom = JournalSegmentFiles.endOfData(segment);
    publishMessages(10);
    final long zeroedUntil = JournalSegmentFiles.awaitAppendsStopped(segment, zeroedFrom);

    // when - the range reads back as zeros, and replay reaches it
    JournalSegmentFiles.zero(segment, zeroedFrom, zeroedUntil);
    followerPartitions.resumeProcessing();
    publishMessages(10);

    // then - catching up is not an outcome here, as it would mean that nothing was zeroed
    Awaitility.await("follower reports its partition as not healthy")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(partitionHealthOf(follower))
                    .isNotEqualTo(PartitionBrokerHealth.HEALTHY));
  }

  @Test
  void shouldElectAnotherLeaderWhenTheLeaderCannotReplicateZeroedCommittedEntries()
      throws IOException {
    // given - a follower that misses committed entries, which read back as zeros on the leader
    final var leader = cluster.leaderForPartition(PARTITION_ID);
    final var follower =
        cluster.brokers().values().stream().filter(b -> b != leader).findFirst().orElseThrow();

    try (final var leaderClient = leader.newClientBuilder().build()) {
      publishMessages(leaderClient, 10);
      follower.stop();

      final var segment = onlySegmentOf(leader);
      final long zeroedFrom = JournalSegmentFiles.awaitAppendsStopped(segment, 0);
      publishMessages(leaderClient, 10);
      final long zeroedUntil = JournalSegmentFiles.awaitAppendsStopped(segment, zeroedFrom);
      final long processedPosition = processedPosition(PartitionsActuator.of(leader));
      JournalSegmentFiles.zero(segment, zeroedFrom, zeroedUntil);

      // when - the leader has to read the zeroed entries for the follower
      follower.start();

      // then - another broker leads, and the follower replays the entries it got from it
      final int leaderId = Integer.parseInt(leader.nodeId().id());
      final var followerPartitions = PartitionsActuator.of(follower);
      Awaitility.await("another broker leads the partition, and the follower caught up")
          .atMost(Duration.ofSeconds(60))
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                assertThat(leaderOf(leaderClient)).isNotNull().isNotEqualTo(leaderId);
                assertThat(partitionHealthOf(leaderClient, follower))
                    .contains(PartitionBrokerHealth.HEALTHY);
                assertThat(processedPosition(followerPartitions))
                    .isGreaterThanOrEqualTo(processedPosition);
              });
      publishMessages(leaderClient, 1);
    }
  }

  private void publishMessages(final int count) {
    publishMessages(client, count);
  }

  private static void publishMessages(final CamundaClient client, final int count) {
    for (int i = 0; i < count; i++) {
      client
          .newPublishMessageCommand()
          .messageName("msg-" + UUID.randomUUID())
          .correlationKey("key-" + UUID.randomUUID())
          .send()
          .join();
    }
  }

  private void awaitFollowerReplayedEverything(
      final PartitionsActuator leaderPartitions, final PartitionsActuator followerPartitions) {
    Awaitility.await("follower replayed everything the leader processed")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(processedPosition(followerPartitions))
                    .isPositive()
                    .isEqualTo(processedPosition(leaderPartitions)));
  }

  private static long processedPosition(final PartitionsActuator partitions) {
    final var status = partitions.query().get(PARTITION_ID);
    assertThat(status).describedAs("status of partition %d", PARTITION_ID).isNotNull();
    assertThat(status.processedPosition())
        .describedAs("processed position of partition %d, %s", PARTITION_ID, status)
        .isNotNull();
    return status.processedPosition();
  }

  private PartitionBrokerHealth partitionHealthOf(final TestStandaloneBroker broker) {
    return partitionHealthOf(client, broker).orElseThrow();
  }

  private static Optional<PartitionBrokerHealth> partitionHealthOf(
      final CamundaClient client, final TestStandaloneBroker broker) {
    final int nodeId = Integer.parseInt(broker.nodeId().id());
    return client.newTopologyRequest().send().join().getBrokers().stream()
        .filter(b -> b.getNodeId() == nodeId)
        .flatMap(b -> b.getPartitions().stream())
        .filter(p -> p.getPartitionId() == PARTITION_ID)
        .findFirst()
        .map(p -> p.getHealth());
  }

  /** Returns the node id of the broker leading the partition, or null if there is none. */
  private static Integer leaderOf(final CamundaClient client) {
    return client.newTopologyRequest().send().join().getBrokers().stream()
        .filter(
            b ->
                b.getPartitions().stream()
                    .anyMatch(p -> p.getPartitionId() == PARTITION_ID && p.isLeader()))
        .map(b -> b.getNodeId())
        .findFirst()
        .orElse(null);
  }

  private static Path onlySegmentOf(final TestStandaloneBroker broker) {
    final var segments = JournalSegmentFiles.writtenSegmentsOf(broker, PARTITION_ID);
    assertThat(segments).describedAs("journal segments of the broker").hasSize(1);
    return segments.getFirst();
  }
}
