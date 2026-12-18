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
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Desired target specification for a single zone: equal usable broker capacity, zone-local
 * replication factor, per-tenant positive replica shares, and desired partition set.
 */
record DesiredZone(
    Set<MemberId> brokers,
    long brokerCapacity,
    int replicationFactor,
    Map<String, Long> tenantShares,
    Set<PartitionId> partitions) {

  DesiredZone {
    Objects.requireNonNull(brokers, "brokers must not be null");
    Objects.requireNonNull(tenantShares, "tenantShares must not be null");
    Objects.requireNonNull(partitions, "partitions must not be null");

    if (brokerCapacity <= 0L) {
      throw new IllegalArgumentException("brokerCapacity must be > 0, but was " + brokerCapacity);
    }
    if (replicationFactor <= 0) {
      throw new IllegalArgumentException(
          "replicationFactor must be > 0, but was " + replicationFactor);
    }

    final var sortedBrokers =
        brokers.stream()
            .map(broker -> Objects.requireNonNull(broker, "broker must not be null"))
            .sorted(MemberId.ID_COMPARATOR)
            .toList();
    brokers = Collections.unmodifiableSet(new LinkedHashSet<>(sortedBrokers));

    final var normalizedShares = new TreeMap<String, Long>();
    for (final var entry : tenantShares.entrySet()) {
      final String tenant = Objects.requireNonNull(entry.getKey(), "tenant must not be null");
      final Long share = Objects.requireNonNull(entry.getValue(), "share must not be null");
      if (share <= 0L) {
        throw new IllegalArgumentException(
            "Tenant '" + tenant + "' share must be > 0, but was " + share);
      }
      normalizedShares.put(tenant, share);
    }
    tenantShares = Collections.unmodifiableMap(normalizedShares);

    final var normalizedPartitions = new TreeSet<PartitionId>();
    for (final PartitionId partitionId : partitions) {
      Objects.requireNonNull(partitionId, "partitionId must not be null");
      if (!tenantShares.containsKey(partitionId.group())) {
        throw new IllegalArgumentException(
            "Missing desired share for tenant '"
                + partitionId.group()
                + "' of partition "
                + partitionId);
      }
      normalizedPartitions.add(partitionId);
    }
    partitions = Collections.unmodifiableSet(normalizedPartitions);
  }

  long shareOf(final PartitionId partitionId) {
    Objects.requireNonNull(partitionId, "partitionId must not be null");
    final Long share = tenantShares.get(partitionId.group());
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
