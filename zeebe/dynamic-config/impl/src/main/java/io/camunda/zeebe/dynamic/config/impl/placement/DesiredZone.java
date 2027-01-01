/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;

/**
 * Desired target specification for a single zone: equal usable broker capacity, zone-local
 * replication factor, per-tenant positive replica shares, and desired partition set.
 */
record DesiredZone(
    SortedSet<MemberId> brokers,
    double brokerCapacity,
    int replicationFactor,
    SortedMap<String, Double> tenantShares,
    SortedSet<PartitionId> partitions) {

  DesiredZone {

    if (!Double.isFinite(brokerCapacity) || brokerCapacity <= 0.0) {
      throw new IllegalArgumentException(
          "Expected brokerCapacity to be finite and > 0, but was " + brokerCapacity);
    }
    if (replicationFactor <= 0) {
      throw new IllegalArgumentException(
          "Expected replicationFactor to be > 0, but was " + replicationFactor);
    }

    final var normalized = PlacementSupport.normalizeZone(brokers, tenantShares);
    brokers = normalized.brokers();
    tenantShares = normalized.tenantShares();
    PlacementSupport.validateSharesForPartitions(tenantShares, partitions, "desired");
    partitions = PlacementSupport.sortedPartitions(partitions);
  }

  DesiredZone(
      final Set<MemberId> brokers,
      final double brokerCapacity,
      final int replicationFactor,
      final Map<String, Double> tenantShares,
      final Set<PartitionId> partitions) {
    this(
        PlacementSupport.sortedBrokers(brokers),
        brokerCapacity,
        replicationFactor,
        PlacementSupport.validatedShares(tenantShares),
        PlacementSupport.sortedPartitions(partitions));
  }

  double shareOf(final PartitionId partitionId) {
    final var share = tenantShares.get(partitionId.group());
    if (share == null) {
      throw new IllegalArgumentException(
          "Missing desired share for tenant '" + partitionId.group() + "'");
    }
    return share;
  }

  ZoneState toState(final ZonePlacement placement) {
    return new ZoneState(brokers, tenantShares, placement);
  }
}
