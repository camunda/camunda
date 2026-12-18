/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.client.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.zeebe.broker.client.api.PartitionGroupHealth;
import io.camunda.zeebe.broker.client.api.PartitionGroupHealth.Status;
import io.camunda.zeebe.broker.client.impl.BrokerClientTopologyImpl.ConfiguredClusterState;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class PartitionGroupHealthTest {

  private static final BrokerMemberId BROKER_ID = BrokerMemberId.from(1);
  private final BrokerInfo broker =
      new BrokerInfo().setBrokerId(BROKER_ID.nodeIdx(), BROKER_ID.zone());

  @Test
  void shouldReportDownWithoutBrokers() {
    // given
    final var topology = topology(List.of(), List.of(1));

    // when
    final var health = PartitionGroupHealth.of(topology);

    // then
    assertThat(health).isEqualTo(new PartitionGroupHealth(Status.DOWN, Map.of()));
  }

  @Test
  void shouldReportDownWithoutPartitions() {
    // given
    final var topology = topology(List.of(broker), List.of());

    // when
    final var health = PartitionGroupHealth.of(topology);

    // then
    assertThat(health).isEqualTo(new PartitionGroupHealth(Status.DOWN, Map.of()));
  }

  @ParameterizedTest
  @CsvSource({"HEALTHY, HEALTHY, UP", "UNHEALTHY, DEAD, DOWN", "HEALTHY, UNHEALTHY, DEGRADED"})
  void shouldAggregatePartitionLeaderHealth(
      final PartitionHealthStatus first,
      final PartitionHealthStatus second,
      final Status expectedStatus) {
    // given
    broker.setLeaderForPartition(1, 1).addPartitionHealth(1, first);
    broker.setLeaderForPartition(2, 1).addPartitionHealth(2, second);
    final var topology = topology(List.of(broker), List.of(1, 2));

    // when
    final var health = PartitionGroupHealth.of(topology);

    // then
    assertThat(health)
        .isEqualTo(new PartitionGroupHealth(expectedStatus, Map.of(1, first, 2, second)));
  }

  @Test
  void shouldReportDegradedWhenOneLeaderIsMissingAndTheOtherIsDead() {
    // given
    broker.setLeaderForPartition(2, 1).setPartitionDead(2);
    final var topology = topology(List.of(broker), List.of(1, 2));

    // when
    final var health = PartitionGroupHealth.of(topology);

    // then
    assertThat(health.status()).isEqualTo(Status.DEGRADED);
    assertThat(health.partitions())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(1, PartitionHealthStatus.NULL_VAL, 2, PartitionHealthStatus.DEAD));
  }

  private static BrokerClientTopologyImpl topology(
      final List<BrokerInfo> brokers, final List<Integer> partitions) {
    final var configuration =
        new ConfiguredClusterState(1, partitions.size(), 1, partitions, 0, "cluster", 0, Map.of());
    return BrokerClientTopologyImpl.fromMemberProperties(brokers, configuration);
  }
}
