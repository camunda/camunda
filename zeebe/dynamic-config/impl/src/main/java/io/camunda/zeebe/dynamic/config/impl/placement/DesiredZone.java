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
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Desired target specification for a single zone: equal usable broker capacity, zone-local
 * replication factor, per-tenant positive replica shares, and desired partition set.
 */
record DesiredZone(
    Set<MemberId> brokers,
    double brokerCapacity,
    int replicationFactor,
    Map<String, Double> tenantShares,
    Set<PartitionId> partitions) {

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

    final var normalizedPartitions = new TreeSet<PartitionId>();
    normalizedPartitions.addAll(partitions);
    partitions = Collections.unmodifiableSet(normalizedPartitions);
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
