/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import io.atomix.cluster.MemberId;
import java.util.Map;
import java.util.Set;

/**
 * Current state of a single zone before planning: its member brokers, active per-tenant shares, and
 * current partition placement.
 */
record ZoneState(Set<MemberId> brokers, Map<String, Double> tenantShares, ZonePlacement placement) {

  private static final ZoneState EMPTY = new ZoneState(Set.of(), Map.of(), ZonePlacement.empty());

  ZoneState {

    final var normalized = PlacementSupport.normalizeZone(brokers, tenantShares);
    brokers = normalized.brokers();
    tenantShares = normalized.tenantShares();
    PlacementSupport.validateSharesForPartitions(
        tenantShares, placement.assignments().keySet(), "current");

    for (final var entry : placement.assignments().entrySet()) {
      final var partitionId = entry.getKey();
      for (final var host : entry.getValue()) {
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
