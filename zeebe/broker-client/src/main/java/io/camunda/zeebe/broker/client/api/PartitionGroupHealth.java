/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.client.api;

import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Leader health for one physical tenant, shared by general cluster and lifecycle health. */
public record PartitionGroupHealth(Status status, Map<Integer, PartitionHealthStatus> partitions) {

  public enum Status {
    UP,
    DEGRADED,
    DOWN
  }

  public static PartitionGroupHealth of(final BrokerClusterState topology) {
    if (topology.getBrokers().isEmpty() || topology.getPartitions().isEmpty()) {
      return new PartitionGroupHealth(Status.DOWN, Map.of());
    }
    final var partitions = new HashMap<Integer, PartitionHealthStatus>();
    var allHealthy = true;
    var allUnhealthy = true;
    for (final var partition : topology.getPartitions()) {
      final var leader = topology.getLeaderForPartition(partition);
      final var health =
          leader == null
              ? PartitionHealthStatus.NULL_VAL
              : Objects.requireNonNullElse(
                  topology.getPartitionHealth(leader, partition), PartitionHealthStatus.NULL_VAL);
      partitions.put(partition, health);
      allHealthy &= health == PartitionHealthStatus.HEALTHY;
      allUnhealthy &=
          health == PartitionHealthStatus.UNHEALTHY || health == PartitionHealthStatus.DEAD;
    }
    final var status = allHealthy ? Status.UP : allUnhealthy ? Status.DOWN : Status.DEGRADED;
    return new PartitionGroupHealth(status, Map.copyOf(partitions));
  }
}
