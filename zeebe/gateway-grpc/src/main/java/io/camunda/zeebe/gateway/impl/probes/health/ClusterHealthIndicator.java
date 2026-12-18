/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.probes.health;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.PartitionGroupHealth;
import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

/** Aggregates physical tenants: UP when all are up, DOWN when all are down, DEGRADED otherwise. */
public class ClusterHealthIndicator implements HealthIndicator {

  private static final Status DEGRADED = new Status("DEGRADED");

  private final Supplier<Map<String, BrokerClusterState>> clusterStatesSupplier;

  public ClusterHealthIndicator(
      final Supplier<Map<String, BrokerClusterState>> clusterStatesSupplier) {
    this.clusterStatesSupplier = requireNonNull(clusterStatesSupplier);
  }

  @Override
  public Health health() {
    final var clusterStates = clusterStatesSupplier.get();
    if (clusterStates.isEmpty()) {
      return Health.down().build();
    }

    var allUp = true;
    var allDown = true;
    final var details = new HashMap<String, Object>();
    for (final var entry : clusterStates.entrySet()) {
      final var group = PartitionGroupHealth.of(entry.getValue());
      allUp &= group.status() == PartitionGroupHealth.Status.UP;
      allDown &= group.status() == PartitionGroupHealth.Status.DOWN;
      final var partitions = new HashMap<String, PartitionHealthStatus>();
      group.partitions().forEach((id, health) -> partitions.put("Partition " + id, health));
      details.put(
          entry.getKey(), Map.of("status", group.status().name(), "partitions", partitions));
    }

    final Health.Builder health;
    if (allUp) {
      health = Health.up();
    } else if (allDown) {
      health = Health.down();
    } else {
      health = Health.status(DEGRADED);
    }
    return health.withDetails(details).build();
  }
}
