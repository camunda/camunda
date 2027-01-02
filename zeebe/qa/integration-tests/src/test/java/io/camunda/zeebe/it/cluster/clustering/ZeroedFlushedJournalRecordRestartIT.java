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
import io.camunda.zeebe.qa.util.actuator.BrokerHealthActuator;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**
 * Pins what a broker does on restart for https://github.com/camunda/camunda/issues/69499: flushed
 * entries in a rolled journal segment read back as zeros, as after a lost writeback.
 */
@ZeebeIntegration
final class ZeroedFlushedJournalRecordRestartIT {
  private static final int PARTITION_ID = 1;
  private static final DataSize SEGMENT_SIZE = DataSize.ofKilobytes(128);
  private static final String PAYLOAD = "x".repeat(4 * 1024);

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withEmbeddedGateway(true)
          .withBrokersCount(3)
          .withPartitionsCount(1)
          .withReplicationFactor(3)
          .withBrokerConfig(
              broker ->
                  broker.withUnifiedConfig(
                      cfg -> {
                        cfg.getData()
                            .getPrimaryStorage()
                            .getLogStream()
                            .setLogSegmentSize(SEGMENT_SIZE);
                        // a segment must be larger than a message
                        cfg.getCluster().getNetwork().setMaxMessageSize(DataSize.ofKilobytes(32));
                      }))
          .build();

  @Test
  void shouldNotStartPartitionWhenAFlushedEntryOfARolledSegmentIsZeroed() throws IOException {
    // given - a follower with entries in a segment that has been rolled since
    final var leader = cluster.leaderForPartition(PARTITION_ID);
    final var follower =
        cluster.brokers().values().stream().filter(b -> b != leader).findFirst().orElseThrow();

    try (final var client = leader.newClientBuilder().build()) {
      publishMessages(client, 1);
      Path segment;
      long zeroedFrom;
      // leave room, so that the entries zeroed below all land in this segment
      while (true) {
        segment = activeSegmentOf(follower);
        zeroedFrom = JournalSegmentFiles.awaitAppendsStopped(segment, 0);
        if (zeroedFrom < SEGMENT_SIZE.toBytes() / 2) {
          break;
        }
        publishMessages(client, 5);
      }
      publishMessages(client, 2);
      final long zeroedUntil = JournalSegmentFiles.awaitAppendsStopped(segment, zeroedFrom);
      while (activeSegmentOf(follower).equals(segment)) {
        publishMessages(client, 5);
      }

      // when - the entries read back as zeros after a restart
      follower.stop();
      JournalSegmentFiles.zero(segment, zeroedFrom, zeroedUntil);
      follower.start();

      // then - the follower is up, but never starts the partition, and the others keep serving it
      final var followerPartitions = PartitionsActuator.of(follower);
      Awaitility.await("follower is started, and does not start the partition")
          .atMost(Duration.ofSeconds(60))
          .during(Duration.ofSeconds(10))
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                BrokerHealthActuator.of(follower).startup();
                // the partition is either not known yet, or has no stream processor
                assertThat(followerPartitions.query().get(PARTITION_ID))
                    .satisfiesAnyOf(
                        status -> assertThat(status).isNull(),
                        status -> assertThat(status.status()).isEqualTo("UNKNOWN"));
              });
      publishMessages(client, 1);
    }
  }

  private static Path activeSegmentOf(final TestStandaloneBroker broker) {
    return JournalSegmentFiles.writtenSegmentsOf(broker, PARTITION_ID).getLast();
  }

  private static void publishMessages(final CamundaClient client, final int count) {
    for (int i = 0; i < count; i++) {
      client
          .newPublishMessageCommand()
          .messageName("msg-" + UUID.randomUUID())
          .correlationKey("key-" + UUID.randomUUID())
          .variables(Map.of("payload", PAYLOAD))
          .send()
          .join();
    }
  }
}
