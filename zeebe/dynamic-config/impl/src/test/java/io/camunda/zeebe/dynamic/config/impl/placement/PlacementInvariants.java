/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Independent oracle for placement invariants. Deliberately duplicates the load arithmetic instead
 * of calling production helpers, so a capacity or coverage bug cannot make the tests agree with it.
 */
final class PlacementInvariants {

  private static final double RELATIVE_TOLERANCE = 1e-9;

  private PlacementInvariants() {}

  static Map<MemberId, Double> loadsOf(final ZonePlacement placement, final DesiredZone desired) {
    return loadsOf(desired.brokers(), placement.assignments(), desired.tenantShares());
  }

  static Map<MemberId, Double> loadsOf(final ZoneState state) {
    return loadsOf(state.brokers(), state.placement().assignments(), state.tenantShares());
  }

  private static Map<MemberId, Double> loadsOf(
      final Iterable<MemberId> brokers,
      final Map<? extends PartitionId, ? extends Set<MemberId>> assignments,
      final Map<String, Double> tenantShares) {
    final var loads = new LinkedHashMap<MemberId, Double>();
    for (final var broker : brokers) {
      loads.put(broker, 0.0);
    }
    for (final var entry : assignments.entrySet()) {
      final var share = tenantShares.get(entry.getKey().group());
      for (final var host : entry.getValue()) {
        loads.merge(host, share, Double::sum);
      }
    }
    return loads;
  }

  static double maxLoad(final Map<MemberId, Double> loads) {
    return loads.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
  }

  static boolean exceedsCapacity(final double load, final double capacity) {
    final var tolerance = Math.max(RELATIVE_TOLERANCE * capacity, Math.ulp(capacity));
    return load > capacity + tolerance;
  }

  static void assertValidPlacement(final ZonePlacement placement, final DesiredZone desired) {
    assertThat(placement.assignments().keySet()).isEqualTo(desired.partitions());
    for (final var entry : placement.assignments().entrySet()) {
      assertThat(entry.getValue())
          .hasSize(desired.replicationFactor())
          .isSubsetOf(desired.brokers());
    }
    final var loads = loadsOf(placement, desired);
    assertThat(loads.values())
        .allSatisfy(
            load ->
                assertThat(exceedsCapacity(load, desired.brokerCapacity()))
                    .as("broker load %s must fit capacity %s", load, desired.brokerCapacity())
                    .isFalse());
    final var expectedTotalLoad =
        desired.partitions().stream()
                .mapToDouble(partition -> desired.tenantShares().get(partition.group()))
                .sum()
            * desired.replicationFactor();
    final var actualTotalLoad = loads.values().stream().mapToDouble(Double::doubleValue).sum();
    assertThat(actualTotalLoad)
        .as("total load is conserved")
        .isCloseTo(expectedTotalLoad, within(1e-9 * Math.max(1.0, Math.abs(expectedTotalLoad))));
  }

  static void assertCovered(final ZonePlacement placement, final DesiredZone desired) {
    final long totalReplicas = (long) desired.partitions().size() * desired.replicationFactor();
    final var required = (int) Math.min(totalReplicas, desired.brokers().size());
    final var populated =
        loadsOf(placement, desired).values().stream().filter(load -> load > 0.0).count();
    assertThat(populated).isGreaterThanOrEqualTo(required);
  }
}
