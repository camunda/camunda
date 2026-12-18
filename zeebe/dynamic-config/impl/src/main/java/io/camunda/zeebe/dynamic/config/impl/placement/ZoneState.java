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

/**
 * Current state of a single zone before planning: its member brokers, active per-tenant shares, and
 * current partition placement.
 */
record ZoneState(Set<MemberId> brokers, Map<String, Long> tenantShares, ZonePlacement placement) {

  private static final ZoneState EMPTY = new ZoneState(Set.of(), Map.of(), ZonePlacement.empty());

  ZoneState {
    Objects.requireNonNull(brokers, "brokers must not be null");
    Objects.requireNonNull(tenantShares, "tenantShares must not be null");
    Objects.requireNonNull(placement, "placement must not be null");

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

    for (final var entry : placement.assignments().entrySet()) {
      final PartitionId partitionId = entry.getKey();
      if (!tenantShares.containsKey(partitionId.group())) {
        throw new IllegalArgumentException(
            "Missing current share for tenant '"
                + partitionId.group()
                + "' of partition "
                + partitionId);
      }
      for (final MemberId host : entry.getValue()) {
        if (!brokers.contains(host)) {
          throw new IllegalArgumentException(
              "Current placement assigns partition " + partitionId + " to unknown broker " + host);
        }
      }
    }
  }

  static ZoneState empty() {
    return EMPTY;
  }
}
