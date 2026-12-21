/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static io.camunda.zeebe.dynamic.config.util.PhysicalTenantFixtures.partitionsOf;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.bareNodes;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

record PlacementWorkload(Map<String, Double> shares, Set<PartitionId> partitions) {

  record TenantSpec(double share, int partitionCount) {}

  static PlacementWorkload fromSpecs(final List<TenantSpec> specs) {
    return new PlacementWorkload(Map.of(), Set.of()).addTenants(specs);
  }

  PlacementWorkload addTenants(final List<TenantSpec> specs) {
    final var nextShares = new LinkedHashMap<>(shares);
    final var nextPartitions = new HashSet<>(partitions);
    for (final var spec : specs) {
      final var tenant = "t" + nextShares.size();
      nextShares.put(tenant, spec.share());
      nextPartitions.addAll(partitionsOf(tenant, spec.partitionCount()));
    }
    return new PlacementWorkload(nextShares, nextPartitions);
  }

  String tenantAt(final int index) {
    final var tenants = new ArrayList<>(shares.keySet());
    return tenants.get(Math.floorMod(index, tenants.size()));
  }

  PlacementWorkload withDoubledShare(final String tenant) {
    final var updated = new LinkedHashMap<>(shares);
    updated.computeIfPresent(tenant, (id, share) -> share * 2.0);
    return new PlacementWorkload(updated, partitions);
  }

  double maxShare() {
    return shares.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
  }

  double totalLoad(final int replicationFactor) {
    double total = 0.0;
    for (final var partitionId : partitions) {
      total += Objects.requireNonNull(shares.get(partitionId.group())) * replicationFactor;
    }
    return total;
  }

  double capacityWithOneMaxShareHeadroom(final int brokerCount, final int replicationFactor) {
    return totalLoad(replicationFactor) / brokerCount + maxShare();
  }

  double peakLoadOn(final ZoneState current) {
    final var updated = new ZoneState(current.brokers(), shares, current.placement());
    return PlacementInvariants.maxLoad(PlacementInvariants.loadsOf(updated));
  }

  DesiredZone zoneWithHeadroom(final int brokerCount, final int rf) {
    return toDesiredZone(
        bareNodes(brokerCount), capacityWithOneMaxShareHeadroom(brokerCount, rf), rf);
  }

  DesiredZone toDesiredZone(
      final Set<MemberId> brokers, final double capacity, final int replicationFactor) {
    return new DesiredZone(brokers, capacity, replicationFactor, shares, partitions);
  }

  ZoneState placeSequentially(
      final IncrementalPlacementStrategy strategy, final Set<MemberId> brokers, final int rf) {
    var current = new ZoneState(brokers, Map.of(), ZonePlacement.empty());
    final var sharesSoFar = new LinkedHashMap<String, Double>();
    final var partitionsSoFar = new HashSet<PartitionId>();
    for (final var entry : shares.entrySet()) {
      sharesSoFar.put(entry.getKey(), entry.getValue());
      for (final var partition : partitions) {
        if (entry.getKey().equals(partition.group())) {
          partitionsSoFar.add(partition);
        }
      }
      final var desired =
          new DesiredZone(brokers, Double.MAX_VALUE / 4.0, rf, sharesSoFar, partitionsSoFar);
      current = desired.toState(strategy.plan(current, desired));
    }
    return current;
  }
}
