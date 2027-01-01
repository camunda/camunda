/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;

/**
 * Immutable zone-local partition placement mapping each partition to the distinct brokers hosting
 * its replicas in that zone.
 */
record ZonePlacement(SortedMap<PartitionId, SortedSet<MemberId>> assignments) {

  private static final ZonePlacement EMPTY = new ZonePlacement(Collections.emptySortedMap());

  ZonePlacement {
    assignments = Collections.unmodifiableSortedMap(normalize(assignments));
  }

  ZonePlacement(final Map<PartitionId, ? extends Set<MemberId>> assignments) {
    this(normalize(assignments));
  }

  ZonePlacement(final Collection<PartitionMetadata> distribution) {
    this(toAssignments(distribution));
  }

  static ZonePlacement empty() {
    return EMPTY;
  }

  private static SortedMap<PartitionId, SortedSet<MemberId>> normalize(
      final Map<PartitionId, ? extends Set<MemberId>> assignments) {
    final var normalized = new TreeMap<PartitionId, SortedSet<MemberId>>();
    for (final var entry : assignments.entrySet()) {
      normalized.put(entry.getKey(), PlacementSupport.sortedBrokers(entry.getValue()));
    }
    return normalized;
  }

  private static SortedMap<PartitionId, SortedSet<MemberId>> toAssignments(
      final Collection<PartitionMetadata> distribution) {
    final var assignments = new TreeMap<PartitionId, SortedSet<MemberId>>();
    for (final var metadata : distribution) {
      if (assignments.put(metadata.id(), PlacementSupport.sortedBrokers(metadata.members()))
          != null) {
        throw new IllegalArgumentException(
            "Duplicate partition metadata for partition " + metadata.id());
      }
    }
    return assignments;
  }

  SortedSet<MemberId> hostsOf(final PartitionId partitionId) {
    return assignments.getOrDefault(partitionId, Collections.emptySortedSet());
  }

  int copiedReplicasFrom(final ZonePlacement previous) {
    int copies = 0;
    for (final var entry : assignments.entrySet()) {
      final var previousHosts = previous.hostsOf(entry.getKey());
      for (final var host : entry.getValue()) {
        if (!previousHosts.contains(host)) {
          copies++;
        }
      }
    }
    return copies;
  }
}
