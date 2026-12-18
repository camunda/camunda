/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** Property-based tests checking hard invariants and behavioral contracts across random inputs. */
final class PlacementStrategyPropertyTest {

  private final FullGreedyPlacementStrategy fullGreedy = new FullGreedyPlacementStrategy();
  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  @Property(tries = 50)
  void shouldSatisfyInvariantsAndDeterminismForFullGreedy(
      @ForAll final long seed,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 8) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 12) final int tenantCount) {
    // given
    final int brokerCount = rf + extraBrokers;
    final var rng = new Random(seed);
    final var workload = PlacementWorkload.generate(rng, tenantCount);
    final long totalLoad = totalRequiredLoad(workload, rf);
    final long capacity = Math.max(8L, (totalLoad + brokerCount - 1L) / brokerCount + 8L);
    final var brokers = brokers(brokerCount);
    final var desired =
        new DesiredZone(brokers, capacity, rf, workload.shares(), workload.partitions());

    // when
    final var target = fullGreedy.plan(ZoneState.empty(), desired);
    final var shuffledDesired = shuffleDesired(desired, new Random(seed ^ 0x9E3779B97F4A7C15L));
    final var shuffledTarget = fullGreedy.plan(ZoneState.empty(), shuffledDesired);

    // then
    assertHardInvariants(target, desired);
    assertThat(target).isEqualTo(shuffledTarget);
    final var loads = PlacementSupport.computeLoads(brokers, target.assignments(), desired);
    assertThat(PlacementSupport.nonEmptyBrokerCount(loads))
        .isGreaterThanOrEqualTo(PlacementSupport.requiredPopulatedBrokers(desired));
  }

  @Property(tries = 50)
  void shouldNeverMoveExistingReplicasOnTenantAdd(
      @ForAll final long seed,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 8) final int initialTenants,
      @ForAll @IntRange(min = 1, max = 3) final int addedTenants) {
    // given
    final int brokerCount = rf + extraBrokers;
    final var rng = new Random(seed);
    final var initialWorkload = PlacementWorkload.generate(rng, initialTenants);
    final var combined = initialWorkload.addTenants(rng, addedTenants);
    final long combinedLoad = totalRequiredLoad(combined.shares(), combined.partitions(), rf);
    final long capacity = Math.max(16L, (combinedLoad + brokerCount - 1L) / brokerCount + 16L);
    final var brokers = brokers(brokerCount);
    final var initialDesired =
        new DesiredZone(
            brokers, capacity, rf, initialWorkload.shares(), initialWorkload.partitions());
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);
    final var nextDesired =
        new DesiredZone(brokers, capacity, rf, combined.shares(), combined.partitions());

    // when
    final var target = incremental.plan(current, nextDesired);

    // then
    assertHardInvariants(target, nextDesired);
    for (final PartitionId existing : initialWorkload.partitions()) {
      assertThat(target.hostsOf(existing)).isEqualTo(initialPlacement.hostsOf(existing));
    }
  }

  @Property(tries = 50)
  void shouldMakeZeroMovesWhenShareIncreaseFitsAndAlwaysProduceValidOrExplicitFailure(
      @ForAll final long seed,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 1, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 2, max = 10) final int tenantCount,
      @ForAll final boolean generousHeadroom) {
    // given
    final int brokerCount = rf + extraBrokers;
    final var rng = new Random(seed);
    final var workload = PlacementWorkload.generate(rng, tenantCount);
    final var brokers = brokers(brokerCount);
    final long baseLoad = totalRequiredLoad(workload, rf);
    final long baseCapacity = Math.max(16L, (baseLoad + brokerCount - 1L) / brokerCount + 8L);
    final var initialDesired =
        new DesiredZone(brokers, baseCapacity, rf, workload.shares(), workload.partitions());
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);

    final String changedTenant = "t" + rng.nextInt(tenantCount);
    final var updatedShares = workload.doubledShare(changedTenant);

    final var preRepairLoads =
        PlacementSupport.computeLoads(
            brokers,
            initialPlacement.assignments(),
            new DesiredZone(brokers, Long.MAX_VALUE, rf, updatedShares, workload.partitions()));
    final long peakAfterChange = PlacementSupport.maxLoad(preRepairLoads);
    final long targetCapacity =
        generousHeadroom
            ? peakAfterChange
            : Math.max(
                updatedShares.values().stream().mapToLong(Long::longValue).max().orElse(1L),
                Math.max(
                    baseCapacity,
                    (totalRequiredLoad(updatedShares, workload.partitions(), rf) + brokerCount - 1L)
                        / brokerCount));
    final var current = initialDesired.toState(initialPlacement);
    final var desired =
        new DesiredZone(brokers, targetCapacity, rf, updatedShares, workload.partitions());

    // when / then
    if (peakAfterChange <= targetCapacity) {
      final var target = incremental.plan(current, desired);
      assertThat(target).isEqualTo(initialPlacement);
      assertHardInvariants(target, desired);
      return;
    }

    try {
      final var target = incremental.plan(current, desired);
      assertHardInvariants(target, desired);
    } catch (final InfeasiblePlacementException expected) {
      assertThat(expected.reason()).isNotNull();
    }
  }

  @Property(tries = 50)
  void shouldPopulateAddedBrokersAndNeverTradeEmptyBrokersOnScaleOut(
      @ForAll final long seed,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 4) final int addedBrokers,
      @ForAll @IntRange(min = 1, max = 10) final int tenantCount,
      @ForAll final boolean lowLoad) {
    // given
    final int oldBrokerCount = rf + extraBrokers;
    final int newBrokerCount = oldBrokerCount + addedBrokers;
    final var rng = new Random(seed);
    final var workload = PlacementWorkload.generate(rng, tenantCount);
    final var oldBrokers = brokers(oldBrokerCount);
    final long totalLoad = totalRequiredLoad(workload, rf);
    final long minCap = Math.max(8L, (totalLoad + oldBrokerCount - 1L) / oldBrokerCount + 8L);
    final long capacity = lowLoad ? minCap * 25L : minCap;
    final var initialPlacement = workload.placeSequentially(incremental, oldBrokers, rf);
    final var current = new ZoneState(oldBrokers, workload.shares(), initialPlacement);
    final var initialReplicaCounts = replicaCounts(oldBrokers, initialPlacement);

    final var scaledBrokers = brokers(newBrokerCount);
    final var scaledDesired =
        new DesiredZone(scaledBrokers, capacity, rf, workload.shares(), workload.partitions());

    // when
    final var target = incremental.plan(current, scaledDesired);

    // then
    assertHardInvariants(target, scaledDesired);
    final var loads =
        PlacementSupport.computeLoads(scaledBrokers, target.assignments(), scaledDesired);
    assertThat(PlacementSupport.nonEmptyBrokerCount(loads))
        .isGreaterThanOrEqualTo(PlacementSupport.requiredPopulatedBrokers(scaledDesired));

    // A broker that had exactly 1 replica before scale-out must never be emptied into a new broker
    for (final var entry : initialReplicaCounts.entrySet()) {
      if (entry.getValue() == 1) {
        assertThat(loads.get(entry.getKey()))
            .as("single-replica broker %s must not be emptied on scale-out", entry.getKey())
            .isPositive();
      }
    }
  }

  @Property(tries = 50)
  void shouldRehomeDisplacedReplicasWithOneMaxShareOfHeadroom(
      @ForAll final long seed,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 2, max = 7) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 2) final int removedCount,
      @ForAll @IntRange(min = 1, max = 10) final int tenantCount) {
    // given
    final int oldBrokerCount = rf + extraBrokers;
    final int newBrokerCount = oldBrokerCount - removedCount;
    final var rng = new Random(seed);
    final var workload = PlacementWorkload.generate(rng, tenantCount);
    final var oldBrokers = brokers(oldBrokerCount);
    final long totalLoad = totalRequiredLoad(workload, rf);
    final long capacity = Math.max(8L, (totalLoad + newBrokerCount - 1L) / newBrokerCount + 8L);

    final var initialDesired =
        new DesiredZone(oldBrokers, capacity, rf, workload.shares(), workload.partitions());
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);

    final var remainingBrokers = brokers(newBrokerCount);
    final var desired =
        new DesiredZone(remainingBrokers, capacity, rf, workload.shares(), workload.partitions());

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertHardInvariants(target, desired);
  }

  private static void assertHardInvariants(
      final ZonePlacement placement, final DesiredZone desired) {
    assertThat(placement.assignments().keySet()).isEqualTo(desired.partitions());
    for (final var entry : placement.assignments().entrySet()) {
      assertThat(entry.getValue())
          .hasSize(desired.replicationFactor())
          .isSubsetOf(desired.brokers());
    }
    final var loads =
        PlacementSupport.computeLoads(desired.brokers(), placement.assignments(), desired);
    assertThat(loads.values())
        .allSatisfy(load -> assertThat(load).isLessThanOrEqualTo(desired.brokerCapacity()));
  }

  private static long totalRequiredLoad(final PlacementWorkload workload, final int rf) {
    return totalRequiredLoad(workload.shares(), workload.partitions(), rf);
  }

  private static long totalRequiredLoad(
      final Map<String, Long> shares, final Set<PartitionId> partitions, final int rf) {
    long total = 0L;
    for (final PartitionId partitionId : partitions) {
      total += Objects.requireNonNull(shares.get(partitionId.group())) * rf;
    }
    return total;
  }

  private static Map<MemberId, Integer> replicaCounts(
      final Set<MemberId> brokers, final ZonePlacement placement) {
    final var counts = new LinkedHashMap<MemberId, Integer>(brokers.size());
    for (final MemberId broker : brokers) {
      counts.put(broker, 0);
    }
    for (final Set<MemberId> hosts : placement.assignments().values()) {
      for (final MemberId host : hosts) {
        counts.merge(host, 1, Integer::sum);
      }
    }
    return counts;
  }

  private static DesiredZone shuffleDesired(final DesiredZone desired, final Random rng) {
    final var brokerList = new ArrayList<>(desired.brokers());
    final var partitionList = new ArrayList<>(desired.partitions());
    final var tenantList = new ArrayList<>(desired.tenantShares().keySet());
    Collections.shuffle(brokerList, rng);
    Collections.shuffle(partitionList, rng);
    Collections.shuffle(tenantList, rng);
    final var shuffledShares = new LinkedHashMap<String, Long>(tenantList.size());
    for (final String tenant : tenantList) {
      shuffledShares.put(tenant, Objects.requireNonNull(desired.tenantShares().get(tenant)));
    }
    return new DesiredZone(
        new LinkedHashSet<>(brokerList),
        desired.brokerCapacity(),
        desired.replicationFactor(),
        shuffledShares,
        new LinkedHashSet<>(partitionList));
  }

  private static Set<MemberId> brokers(final int count) {
    final var set = new LinkedHashSet<MemberId>(count);
    for (int i = 0; i < count; i++) {
      set.add(MemberId.from(i));
    }
    return set;
  }
}
