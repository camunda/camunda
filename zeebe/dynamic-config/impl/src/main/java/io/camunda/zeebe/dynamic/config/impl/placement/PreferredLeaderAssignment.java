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
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToDoubleFunction;

/** Assigns election priorities after merging the zone-local replica sets. Never moves data. */
final class PreferredLeaderAssignment {
  // Scoring only: the capacity check reserves the same share for every replica.
  private static final double LEADER_OVERHEAD = 0.30;

  private PreferredLeaderAssignment() {}

  static Map<PartitionId, PartitionMetadata> assign(
      final ZonePlacement placement,
      final DesiredZone desired,
      final List<ZoneSpec> zones,
      final Map<PartitionId, PartitionMetadata> previous) {
    final var priorities = new HashMap<String, Integer>();
    zones.forEach(zone -> priorities.put(zone.name(), zone.priority()));
    final var primaries =
        selectPrimaries(
            placement,
            previous,
            priorities,
            PlacementSupport.computeLoads(placement, desired),
            partition -> desired.shareOf(partition) * LEADER_OVERHEAD);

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
                .thenComparing(member -> member.isInZone(primary.zone()))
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
      final Map<MemberId, Double> baseline,
      final ToDoubleFunction<PartitionId> cost) {
    record Election(PartitionId id, Collection<MemberId> candidates, double weight) {}

    final var elections =
        placement.assignments().entrySet().stream()
            .map(
                entry ->
                    new Election(
                        entry.getKey(),
                        eligibleLeaders(entry.getValue(), zonePriorities),
                        cost.applyAsDouble(entry.getKey())))
            .sorted(
                Comparator.comparingDouble(Election::weight).reversed().thenComparing(Election::id))
            .toList();

    final var load = new HashMap<>(baseline);
    final ToDoubleFunction<MemberId> score = member -> load.getOrDefault(member, 0.0);
    final var preference = Comparator.comparingDouble(score).thenComparing(MemberId.ID_COMPARATOR);
    final var primaries = new LinkedHashMap<PartitionId, MemberId>();
    for (final var election : elections) {
      final var candidates = election.candidates();
      final var primary =
          Optional.ofNullable(previous.get(election.id()))
              .flatMap(PartitionMetadata::getPrimary)
              .filter(candidates::contains)
              .orElseGet(() -> candidates.stream().min(preference).orElseThrow());
      primaries.put(election.id(), primary);
      load.merge(primary, election.weight(), Double::sum);
    }

    // One bounded pass. A transfer must reduce the heavier broker's score, not just swap loads.
    for (final var election : elections) {
      final var source = Objects.requireNonNull(primaries.get(election.id()));
      final var destination = election.candidates().stream().min(preference).orElseThrow();
      final var sourceLoad = PlacementSupport.loadOf(load, source);
      final var destinationAfter = score.applyAsDouble(destination) + election.weight();
      if (sourceLoad > destinationAfter + PlacementSupport.loadTolerance(destinationAfter)) {
        load.put(source, sourceLoad - election.weight());
        load.put(destination, destinationAfter);
        primaries.put(election.id(), destination);
      }
    }
    return primaries;
  }

  private static Collection<MemberId> eligibleLeaders(
      final Collection<MemberId> hosts, final Map<String, Integer> priorities) {
    if (priorities.isEmpty()) {
      return hosts;
    }
    final var highest =
        hosts.stream().mapToInt(host -> zonePriority(host, priorities)).max().orElseThrow();
    return hosts.stream().filter(host -> zonePriority(host, priorities) == highest).toList();
  }

  private static int zonePriority(final MemberId member, final Map<String, Integer> priorities) {
    return Objects.requireNonNull(priorities.get(member.zone()), "Unknown broker zone");
  }
}
