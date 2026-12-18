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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;

record PlacementWorkload(Map<String, Long> shares, Set<PartitionId> partitions) {
  private static final long[] SHARE_CHOICES = {1L, 2L, 4L, 8L};
  private static final int[] PARTITION_COUNTS = {1, 3, 6, 12};

  static PlacementWorkload generate(final Random rng, final int tenantCount) {
    return new PlacementWorkload(Map.of(), Set.of()).addTenants(rng, tenantCount);
  }

  PlacementWorkload addTenants(final Random rng, final int count) {
    final var nextShares = new LinkedHashMap<>(shares);
    final var nextPartitions = new LinkedHashSet<>(partitions);
    for (int i = 0; i < count; i++) {
      final String tenant = "t" + nextShares.size();
      nextShares.put(tenant, SHARE_CHOICES[rng.nextInt(SHARE_CHOICES.length)]);
      final int partCount = PARTITION_COUNTS[rng.nextInt(PARTITION_COUNTS.length)];
      for (int p = 1; p <= partCount; p++) {
        nextPartitions.add(new PartitionId(tenant, p));
      }
    }
    return new PlacementWorkload(nextShares, nextPartitions);
  }

  Map<String, Long> doubledShare(final String tenant) {
    final var updated = new LinkedHashMap<>(shares);
    updated.computeIfPresent(tenant, (id, share) -> share * 2);
    return updated;
  }

  ZonePlacement placeSequentially(
      final IncrementalPlacementStrategy strategy, final Set<MemberId> brokers, final int rf) {
    ZoneState current = new ZoneState(brokers, Map.of(), ZonePlacement.empty());
    final var sharesSoFar = new LinkedHashMap<String, Long>();
    final var partitionsSoFar = new LinkedHashSet<PartitionId>();
    for (final var entry : shares.entrySet()) {
      sharesSoFar.put(entry.getKey(), entry.getValue());
      for (final PartitionId partition : partitions) {
        if (entry.getKey().equals(partition.group())) {
          partitionsSoFar.add(partition);
        }
      }
      final var desired =
          new DesiredZone(brokers, Long.MAX_VALUE / 4L, rf, sharesSoFar, partitionsSoFar);
      current = desired.toState(strategy.plan(current, desired));
    }
    return current.placement();
  }
}
