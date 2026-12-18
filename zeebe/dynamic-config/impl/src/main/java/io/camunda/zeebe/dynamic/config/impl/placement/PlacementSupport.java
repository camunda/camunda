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
import java.math.BigInteger;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Shared validation, load accounting, and metric helpers for zone-local placement. */
final class PlacementSupport {

  private PlacementSupport() {}

  static Set<MemberId> sortedBrokers(final Set<MemberId> brokers) {
    return Collections.unmodifiableSet(
        new LinkedHashSet<>(brokers.stream().sorted(MemberId.ID_COMPARATOR).toList()));
  }

  static Map<String, Long> validatedShares(final Map<String, Long> shares) {
    shares.forEach(
        (tenant, share) -> {
          if (share <= 0L) {
            throw new IllegalArgumentException(
                "Tenant '" + tenant + "' share must be > 0, but was " + share);
          }
        });
    return Collections.unmodifiableMap(new TreeMap<>(shares));
  }

  static void validateFeasibilityLowerBounds(final DesiredZone desired) {
    if (desired.partitions().isEmpty()) {
      return;
    }
    final int brokerCount = desired.brokers().size();
    final int rf = desired.replicationFactor();
    if (brokerCount < rf) {
      throw InfeasiblePlacementException.provenInfeasible(
          "need " + rf + " distinct brokers per partition, but only " + brokerCount + " available");
    }

    final long capacity = desired.brokerCapacity();
    BigInteger totalRequiredLoad = BigInteger.ZERO;
    final BigInteger rfBig = BigInteger.valueOf(rf);
    for (final PartitionId partitionId : desired.partitions()) {
      final long share = desired.shareOf(partitionId);
      if (share > capacity) {
        throw InfeasiblePlacementException.provenInfeasible(
            "tenant '"
                + partitionId.group()
                + "' share "
                + share
                + " exceeds broker capacity "
                + capacity);
      }
      totalRequiredLoad = totalRequiredLoad.add(BigInteger.valueOf(share).multiply(rfBig));
    }

    final BigInteger totalZoneCapacity =
        BigInteger.valueOf(brokerCount).multiply(BigInteger.valueOf(capacity));
    if (totalRequiredLoad.compareTo(totalZoneCapacity) > 0) {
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
            Comparator.comparingLong(desired::shareOf)
                .reversed()
                .thenComparing(Comparator.naturalOrder()))
        .toList();
  }

  static Map<MemberId, Long> computeLoads(
      final Collection<MemberId> brokers,
      final Map<PartitionId, Set<MemberId>> layout,
      final DesiredZone desired) {
    final var loads = new LinkedHashMap<MemberId, Long>(brokers.size());
    for (final MemberId broker : brokers) {
      loads.put(broker, 0L);
    }
    for (final var entry : layout.entrySet()) {
      final long share = desired.shareOf(entry.getKey());
      for (final MemberId host : entry.getValue()) {
        final Long current = loads.get(host);
        if (current == null) {
          throw new IllegalStateException("Placement references unknown broker " + host);
        }
        loads.put(host, Math.addExact(current, share));
      }
    }
    return loads;
  }

  static long loadOf(final Map<MemberId, Long> loads, final MemberId broker) {
    return Objects.requireNonNull(loads.get(broker), "Missing broker load");
  }

  static long maxLoad(final Map<MemberId, Long> loads) {
    return loads.isEmpty() ? 0L : Collections.max(loads.values());
  }

  static int nonEmptyBrokerCount(final Map<MemberId, Long> loads) {
    return loads.size() - Collections.frequency(loads.values(), 0L);
  }

  static int requiredPopulatedBrokers(final DesiredZone desired) {
    final long totalReplicas =
        (long) desired.partitions().size() * (long) desired.replicationFactor();
    return (int) Math.min(totalReplicas, desired.brokers().size());
  }

  static double peakUtilizationPct(final Map<MemberId, Long> loads, final long brokerCapacity) {
    return 100.0 * maxLoad(loads) / brokerCapacity;
  }

  static double utilizationVariancePctSq(
      final Map<MemberId, Long> loads, final long brokerCapacity) {
    if (loads.isEmpty()) {
      return 0.0;
    }
    double sum = 0.0;
    for (final long load : loads.values()) {
      sum += load;
    }
    final double mean = sum / loads.size();
    double sumSquaredDiffPct = 0.0;
    for (final long load : loads.values()) {
      final double diffPct = 100.0 * (load - mean) / brokerCapacity;
      sumSquaredDiffPct += diffPct * diffPct;
    }
    return sumSquaredDiffPct / loads.size();
  }

  static double utilizationStdDevPct(final Map<MemberId, Long> loads, final long brokerCapacity) {
    return Math.sqrt(utilizationVariancePctSq(loads, brokerCapacity));
  }

  static void verifyTargetInvariants(final ZonePlacement target, final DesiredZone desired) {
    if (!target.assignments().keySet().equals(desired.partitions())) {
      throw new IllegalStateException("Target placement partition set does not match desired");
    }
    final int rf = desired.replicationFactor();
    for (final var entry : target.assignments().entrySet()) {
      final Set<MemberId> hosts = entry.getValue();
      if (hosts.size() != rf) {
        throw new IllegalStateException(
            "Partition " + entry.getKey() + " has " + hosts.size() + " replicas instead of " + rf);
      }
      if (!desired.brokers().containsAll(hosts)) {
        throw new IllegalStateException(
            "Partition " + entry.getKey() + " uses brokers outside desired zone");
      }
    }
    final var loads = computeLoads(desired.brokers(), target.assignments(), desired);
    final long peak = maxLoad(loads);
    if (peak > desired.brokerCapacity()) {
      throw new IllegalStateException(
          "Target placement exceeds broker capacity: peak="
              + peak
              + ", capacity="
              + desired.brokerCapacity());
    }
  }
}
