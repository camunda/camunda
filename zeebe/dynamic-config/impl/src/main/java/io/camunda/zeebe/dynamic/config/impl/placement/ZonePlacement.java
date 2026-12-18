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
 * Immutable zone-local partition placement mapping each partition to the distinct brokers hosting
 * its replicas in that zone.
 */
record ZonePlacement(Map<PartitionId, Set<MemberId>> assignments) {

  private static final ZonePlacement EMPTY = new ZonePlacement(Map.of());

  ZonePlacement {
    Objects.requireNonNull(assignments, "assignments must not be null");
    final var normalized = new TreeMap<PartitionId, Set<MemberId>>();
    for (final var entry : assignments.entrySet()) {
      final PartitionId partitionId =
          Objects.requireNonNull(entry.getKey(), "partitionId must not be null");
      final Set<MemberId> hosts =
          Objects.requireNonNull(entry.getValue(), "hosts must not be null");
      final var sortedHosts =
          hosts.stream()
              .map(host -> Objects.requireNonNull(host, "host must not be null"))
              .sorted(MemberId.ID_COMPARATOR)
              .toList();
      normalized.put(partitionId, Collections.unmodifiableSet(new LinkedHashSet<>(sortedHosts)));
    }
    assignments = Collections.unmodifiableMap(normalized);
  }

  static ZonePlacement empty() {
    return EMPTY;
  }

  Set<MemberId> hostsOf(final PartitionId partitionId) {
    Objects.requireNonNull(partitionId, "partitionId must not be null");
    return assignments.getOrDefault(partitionId, Set.of());
  }

  int copiedReplicasFrom(final ZonePlacement previous) {
    Objects.requireNonNull(previous, "previous must not be null");
    int copies = 0;
    for (final var entry : assignments.entrySet()) {
      final Set<MemberId> previousHosts = previous.hostsOf(entry.getKey());
      for (final MemberId host : entry.getValue()) {
        if (!previousHosts.contains(host)) {
          copies++;
        }
      }
    }
    return copies;
  }
}
