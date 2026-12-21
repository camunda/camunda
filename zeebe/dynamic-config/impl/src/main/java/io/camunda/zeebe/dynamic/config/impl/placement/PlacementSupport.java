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
import java.math.BigDecimal;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/** Shared validation, load accounting, and metric helpers for zone-local placement. */
final class PlacementSupport {

  private static final double CAPACITY_RELATIVE_TOLERANCE = 1e-9;
  private static final BigDecimal CAPACITY_RELATIVE_TOLERANCE_DECIMAL =
      BigDecimal.valueOf(CAPACITY_RELATIVE_TOLERANCE);

  private PlacementSupport() {}

  record NormalizedZone(SortedSet<MemberId> brokers, SortedMap<String, Double> tenantShares) {}

  static NormalizedZone normalizeZone(
      final Collection<MemberId> brokers, final Map<String, Double> tenantShares) {
    return new NormalizedZone(sortedBrokers(brokers), validatedShares(tenantShares));
  }

  static SortedSet<MemberId> sortedBrokers(final Collection<MemberId> brokers) {
    final var sorted = new TreeSet<>(MemberId.ID_COMPARATOR);
    sorted.addAll(brokers);
    return Collections.unmodifiableSortedSet(sorted);
  }

  static SortedSet<PartitionId> sortedPartitions(final Collection<PartitionId> partitions) {
    final var sorted = new TreeSet<>(partitions);
    return Collections.unmodifiableSortedSet(sorted);
  }

  /**
   * Returns whether a load exceeds capacity by more than floating-point rounding noise. The
   * relative tolerance keeps exact fits such as 0.1 + 0.2 against 0.3 valid without allowing
   * meaningful overcommit.
   */
  static boolean exceedsCapacity(final double load, final double capacity) {
    final var tolerance = Math.max(CAPACITY_RELATIVE_TOLERANCE * capacity, Math.ulp(capacity));
    return load > capacity + tolerance;
  }

  static boolean exceedsCapacity(final BigDecimal load, final BigDecimal capacity) {
    final var tolerance = capacity.multiply(CAPACITY_RELATIVE_TOLERANCE_DECIMAL);
    return load.compareTo(capacity.add(tolerance)) > 0;
  }

  static SortedMap<String, Double> validatedShares(final Map<String, Double> shares) {
    shares.forEach(
        (tenant, share) -> {
          if (!Double.isFinite(share) || share <= 0.0) {
            throw new IllegalArgumentException(
                "Tenant '" + tenant + "' share must be finite and > 0, but was " + share);
          }
        });
    return Collections.unmodifiableSortedMap(new TreeMap<>(shares));
  }

  static void validateSharesForPartitions(
      final Map<String, Double> tenantShares,
      final Collection<PartitionId> partitions,
      final String shareKind) {
    for (final var partitionId : partitions) {
      if (!tenantShares.containsKey(partitionId.group())) {
        throw new IllegalArgumentException(
            "Missing "
                + shareKind
                + " share for tenant '"
                + partitionId.group()
                + "' of partition "
                + partitionId);
      }
    }
  }

  static void validateFeasibilityLowerBounds(final DesiredZone desired) {
    if (desired.partitions().isEmpty()) {
      return;
    }
    final var brokerCount = desired.brokers().size();
    final var rf = desired.replicationFactor();
    if (brokerCount < rf) {
      throw InfeasiblePlacementException.provenInfeasible(
          "need " + rf + " distinct brokers per partition, but only " + brokerCount + " available");
    }

    final var capacity = desired.brokerCapacity();
    var totalRequiredLoad = BigDecimal.ZERO;
    for (final var partitionId : desired.partitions()) {
      final var share = desired.shareOf(partitionId);
      if (exceedsCapacity(share, capacity)) {
        throw InfeasiblePlacementException.provenInfeasible(
            "tenant '"
                + partitionId.group()
                + "' share "
                + share
                + " exceeds broker capacity "
                + capacity);
      }
      totalRequiredLoad =
          totalRequiredLoad.add(BigDecimal.valueOf(share).multiply(BigDecimal.valueOf(rf)));
    }

    final var totalZoneCapacity =
        BigDecimal.valueOf(brokerCount).multiply(BigDecimal.valueOf(capacity));
    if (exceedsCapacity(totalRequiredLoad, totalZoneCapacity)) {
      throw InfeasiblePlacementException.provenInfeasible(
          "total required load "
              + totalRequiredLoad
              + " exceeds total zone capacity "
              + totalZoneCapacity);
    }
  }

  static List<PartitionId> sortPartitionsByShareDescending(
      final Collection<PartitionId> partitions, final DesiredZone desired) {
    return partitions.stream()
        .sorted(
            Comparator.comparingDouble(desired::shareOf)
                .reversed()
                .thenComparing(Comparator.naturalOrder()))
        .toList();
  }

  static Map<MemberId, Double> computeLoads(final ZoneState state) {
    return computeLoads(state.brokers(), state.placement().assignments(), state.tenantShares());
  }

  static Map<MemberId, Double> computeLoads(
      final ZonePlacement placement, final DesiredZone desired) {
    return computeLoads(desired.brokers(), placement.assignments(), desired.tenantShares());
  }

  static Map<MemberId, Double> computeLoads(
      final Collection<MemberId> brokers,
      final Map<PartitionId, ? extends Set<MemberId>> layout,
      final Map<String, Double> tenantShares) {
    final var loads = new LinkedHashMap<MemberId, Double>(brokers.size());
    for (final var broker : brokers) {
      loads.put(broker, 0.0);
    }
    for (final var entry : layout.entrySet()) {
      final var share = tenantShares.get(entry.getKey().group());
      if (share == null) {
        throw new IllegalArgumentException(
            "Missing share for tenant '" + entry.getKey().group() + "'");
      }
      for (final var host : entry.getValue()) {
        final var current = loads.get(host);
        if (current == null) {
          throw new IllegalStateException("Placement references unknown broker " + host);
        }
        loads.put(host, current + share);
      }
    }
    return loads;
  }

  static double loadOf(final Map<MemberId, Double> loads, final MemberId broker) {
    return Objects.requireNonNull(loads.get(broker), "Missing broker load");
  }

  static double maxLoad(final Map<MemberId, Double> loads) {
    return loads.isEmpty() ? 0.0 : Collections.max(loads.values());
  }

  static int nonEmptyBrokerCount(final Map<MemberId, Double> loads) {
    return (int) loads.values().stream().filter(load -> load > 0.0).count();
  }

  static int requiredPopulatedBrokers(final DesiredZone desired) {
    final var totalReplicas =
        (long) desired.partitions().size() * (long) desired.replicationFactor();
    return (int) Math.min(totalReplicas, desired.brokers().size());
  }

  static double peakUtilizationPct(final Map<MemberId, Double> loads, final double brokerCapacity) {
    return 100.0 * maxLoad(loads) / brokerCapacity;
  }

  static double utilizationVariancePctSq(
      final Map<MemberId, Double> loads, final double brokerCapacity) {
    if (loads.isEmpty()) {
      return 0.0;
    }
    double sum = 0.0;
    for (final var load : loads.values()) {
      sum += load;
    }
    final var mean = sum / loads.size();
    double sumSquaredDiffPct = 0.0;
    for (final var load : loads.values()) {
      final var diffPct = 100.0 * (load - mean) / brokerCapacity;
      sumSquaredDiffPct += diffPct * diffPct;
    }
    return sumSquaredDiffPct / loads.size();
  }

  static double utilizationStdDevPct(
      final Map<MemberId, Double> loads, final double brokerCapacity) {
    return Math.sqrt(utilizationVariancePctSq(loads, brokerCapacity));
  }

  static void verifyTargetInvariants(final ZonePlacement target, final DesiredZone desired) {
    if (!target.assignments().keySet().equals(desired.partitions())) {
      throw new IllegalStateException("Target placement partition set does not match desired");
    }
    final var rf = desired.replicationFactor();
    for (final var entry : target.assignments().entrySet()) {
      final var hosts = entry.getValue();
      if (hosts.size() != rf) {
        throw new IllegalStateException(
            "Partition " + entry.getKey() + " has " + hosts.size() + " replicas instead of " + rf);
      }
      if (!desired.brokers().containsAll(hosts)) {
        throw new IllegalStateException(
            "Partition " + entry.getKey() + " uses brokers outside desired zone");
      }
    }
    final var loads = computeLoads(target, desired);
    final var peak = maxLoad(loads);
    if (exceedsCapacity(peak, desired.brokerCapacity())) {
      throw new IllegalStateException(
          "Target placement exceeds broker capacity: peak="
              + peak
              + ", capacity="
              + desired.brokerCapacity());
    }
  }
}
