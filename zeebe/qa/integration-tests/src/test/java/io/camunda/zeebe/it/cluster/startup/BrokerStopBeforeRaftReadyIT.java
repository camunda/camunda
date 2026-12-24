/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.startup;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.partitioning.PartitionManagerImpl;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A broker stops while its Raft partition waits to become ready. The shutdown interrupts the
 * partition startup. The partition manager must treat this as an aborted startup, not as a failed
 * one.
 */
@ZeebeIntegration
final class BrokerStopBeforeRaftReadyIT {

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withEmbeddedGateway(true)
          .withBrokersCount(2)
          .withPartitionsCount(1)
          .withReplicationFactor(2)
          .build();

  @Test
  @Timeout(value = 3, unit = TimeUnit.MINUTES)
  void shouldAbortPartitionStartupWhenBrokerStopsBeforeRaftIsReady() {
    // given
    final var broker0 = cluster.brokers().get(MemberId.from("0"));
    final var broker1 = cluster.brokers().get(MemberId.from("1"));
    broker1.stop();
    broker0.stop();

    // broker 1 stays down, so partition 1 cannot elect a leader and never becomes ready
    broker0.start();
    final var partitionManager =
        broker0.bean(Broker.class).getBrokerContext().getPartitionManager();
    // the Raft bootstrap step stores the Raft partition before it bootstraps Raft; a later step
    // creates the Zeebe partition
    Awaitility.await("Raft bootstrap step runs")
        .atMost(Duration.ofMinutes(1))
        .until(() -> !partitionManager.getRaftPartitions().isEmpty());
    assertThat(partitionManager.getZeebePartitions()).isEmpty();

    // the broker start resets the log configuration, so start the capture after it
    try (final var partitionLogs = LogCapturer.capturing(PartitionManagerImpl.class, Level.INFO)) {
      // when
      broker0.stop();

      // then
      assertThat(partitionLogs.messages())
          .contains("Aborting startup of partition 1")
          .noneMatch(message -> message.startsWith("Failed to start partition"));
    }
  }
}
