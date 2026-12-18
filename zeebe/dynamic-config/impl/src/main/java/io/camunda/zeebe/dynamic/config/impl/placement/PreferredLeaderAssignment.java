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
import io.camunda.zeebe.dynamic.config.state.PartitionDistributorConfig.ZoneSpec;
import io.camunda.zeebe.dynamic.config.util.PartitionPriorityAssigner;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToLongFunction;

/** Assigns election priorities after merging the zone-local replica sets. Never moves data. */
final class PreferredLeaderAssignment {
  // Scoring only: the capacity check reserves the same share for every replica.
  private static final int LEADER_OVERHEAD_PERCENT = 30;

  private PreferredLeaderAssignment() {}

  static Map<PartitionId, PartitionMetadata> assign(
      final ZonePlacement placement,
      final DesiredZone desired,
      final List<ZoneSpec> zones,
      final Map<PartitionId, PartitionMetadata> previous) {
    final var reserved =
        PlacementSupport.computeLoads(desired.brokers(), placement.assignments(), desired);
    reserved.replaceAll((member, share) -> Math.multiplyExact(share, 100L));
    final var priorities = new HashMap<String, Integer>();
    zones.forEach(zone -> priorities.put(zone.name(), zone.priority()));
    final var primaries =
        selectPrimaries(
            placement,
            previous,
            priorities,
            reserved,
            partition -> Math.multiplyExact(desired.shareOf(partition), LEADER_OVERHEAD_PERCENT));

    final var result = new LinkedHashMap<PartitionId, PartitionMetadata>();
    for (final var entry : primaries.entrySet()) {
      final var id = entry.getKey();
      final var primary = entry.getValue();
      final var hosts = placement.hostsOf(id);
      final var members = new ArrayList<>(hosts);
      final var ranks =
          PartitionPriorityAssigner.assignPriorities(
              id, members, primary, desired.brokers().size(), hosts.size());
      if (!zones.isEmpty()) {
        // Preserve the alternating follower order within each zone, but exhaust the
        // primary zone before falling back to the remaining zones in priority order.
        members.sort(
            Comparator.<MemberId>comparingInt(member -> zonePriority(member, priorities))
                .thenComparing(member -> Objects.equals(member.zone(), primary.zone()))
                .thenComparingInt(member -> Objects.requireNonNull(ranks.get(member)))
                .reversed());
        for (int i = 0; i < members.size(); i++) {
          ranks.put(members.get(i), members.size() - i);
        }
      }
      result.put(id, new PartitionMetadata(id, hosts, Map.copyOf(ranks), hosts.size(), primary));
    }
    return result;
  }

  static Map<PartitionId, MemberId> selectPrimaries(
      final ZonePlacement placement,
      final Map<PartitionId, PartitionMetadata> previous,
      final Map<String, Integer> zonePriorities,
      final Map<MemberId, Long> baseline,
      final ToLongFunction<PartitionId> cost) {
    final var load = new HashMap<>(baseline);
    final var primaries = new LinkedHashMap<PartitionId, MemberId>();
    final var partitions =
        placement.assignments().keySet().stream()
            .sorted(
                Comparator.comparingLong(cost).reversed().thenComparing(Comparator.naturalOrder()))
            .toList();
    final var preference =
        Comparator.<MemberId>comparingInt(member -> zonePriority(member, zonePriorities))
            .reversed()
            .thenComparingLong(member -> load.getOrDefault(member, 0L))
            .thenComparing(MemberId.ID_COMPARATOR);

    for (final var id : partitions) {
      final var hosts = placement.hostsOf(id);
      final var best = hosts.stream().min(preference).orElseThrow();
      final var old = previous.get(id);
      final var retained = old == null ? null : old.getPrimary().orElse(null);
      final var primary =
          retained != null
                  && hosts.contains(retained)
                  && zonePriority(retained, zonePriorities) == zonePriority(best, zonePriorities)
              ? retained
              : best;
      primaries.put(id, primary);
      load.merge(primary, cost.applyAsLong(id), Math::addExact);
    }

    // One bounded pass. Transferring the overhead only helps if the source would
    // still be heavier than the destination after subtracting that overhead.
    for (final var entry : primaries.entrySet()) {
      final var id = entry.getKey();
      final var source = entry.getValue();
      final var destination = placement.hostsOf(id).stream().min(preference).orElseThrow();
      final long weight = cost.applyAsLong(id);
      if (load.getOrDefault(source, 0L) - weight > load.getOrDefault(destination, 0L)) {
        load.merge(source, -weight, Math::addExact);
        load.merge(destination, weight, Math::addExact);
        entry.setValue(destination);
      }
    }
    return primaries;
  }

  private static int zonePriority(final MemberId member, final Map<String, Integer> priorities) {
    return priorities.isEmpty()
        ? 0
        : Objects.requireNonNull(priorities.get(member.zone()), "Unknown broker zone");
  }
}
