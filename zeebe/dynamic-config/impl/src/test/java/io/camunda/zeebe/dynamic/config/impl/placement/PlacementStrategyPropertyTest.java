/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.bareNodes;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.dynamic.config.impl.placement.InfeasiblePlacementException.Reason;
import io.camunda.zeebe.dynamic.config.impl.placement.PlacementWorkload.TenantSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.PropertyDefaults;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

/**
 * Generate at least as many brokers as replicas per partition. Unless a test needs an overload,
 * leave room for one largest replica above the average load so greedy placement can succeed.
 */
@PropertyDefaults(tries = 100)
final class PlacementStrategyPropertyTest {

  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  @Property
  void shouldSatisfyInvariantsAndCoverageForInitialPlacement(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 8) final int extraBrokers) {
    // given
    final var desired = workload.zoneWithHeadroom(rf + extraBrokers, rf);

    // when
    final var fromScratch = incremental.planFromScratch(desired);
    final var fromEmpty = incremental.planWithStats(ZoneState.empty(), desired);

    // then
    PlacementInvariants.assertValidPlacement(fromScratch, desired);
    PlacementInvariants.assertCovered(fromScratch, desired);
    assertThat(fromEmpty.placement()).isEqualTo(fromScratch);
    assertThat(fromEmpty.budgetExhausted()).isFalse();
    assertThat(fromEmpty.usedFullFallback()).isFalse();
  }

  @Property
  void shouldProduceSamePlacementRegardlessOfInputIterationOrder(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 8) final int extraBrokers,
      @ForAll final long seed) {
    // given
    final var desired = workload.zoneWithHeadroom(rf + extraBrokers, rf);
    final var reordered = shuffleInputs(desired, seed);

    // when
    final var expected = incremental.planFromScratch(desired);
    final var actual = incremental.planFromScratch(reordered);

    // then
    assertThat(actual).isEqualTo(expected);
  }

  @Property
  void shouldPreserveExistingReplicasWhenNewTenantsFit(
      @ForAll("initialWorkloads") final PlacementWorkload initialWorkload,
      @ForAll("tenantChanges") final List<TenantSpec> addedTenants,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers) {
    // given
    // Size the zone for both sets of tenants so the addition does not change capacity.
    final var combined = initialWorkload.addTenants(addedTenants);
    final var desired = combined.zoneWithHeadroom(rf + extraBrokers, rf);
    final var initial =
        placeInitially(
            initialWorkload.toDesiredZone(desired.brokers(), desired.brokerCapacity(), rf));

    // when
    final var target = incremental.plan(initial, desired);

    // then
    PlacementInvariants.assertValidPlacement(target, desired);
    assertThat(target.assignments()).containsAllEntriesOf(initial.placement().assignments());
    final var addedPartitions = combined.partitions().size() - initialWorkload.partitions().size();
    assertThat(target.copiedReplicasFrom(initial.placement())).isEqualTo(addedPartitions * rf);
  }

  @Property
  void shouldDropRemovedTenantPartitionsWithoutMovingRemaining(
      @ForAll("initialWorkloads") final PlacementWorkload retained,
      @ForAll("tenantChanges") final List<TenantSpec> removedTenants,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers) {
    // given
    // Place all tenants together so replanning the survivors from scratch could move them.
    final var combined = retained.addTenants(removedTenants);
    final var before = combined.zoneWithHeadroom(rf + extraBrokers, rf);
    final var initial = placeInitially(before);
    final var desired = retained.toDesiredZone(before.brokers(), before.brokerCapacity(), rf);

    // when
    final var target = incremental.plan(initial, desired);

    // then
    PlacementInvariants.assertValidPlacement(target, desired);
    assertThat(initial.placement().assignments()).containsAllEntriesOf(target.assignments());
    assertThat(target.copiedReplicasFrom(initial.placement())).isZero();
  }

  @Property
  void shouldMakeZeroMovesWhenShareIncreaseStillFits(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 0, max = 100) final int tenantIndex) {
    // given
    final var before = workload.zoneWithHeadroom(rf + extraBrokers, rf);
    final var initial = placeInitially(before);
    final var updated = workload.withDoubledShare(workload.tenantAt(tenantIndex));
    // Give the existing layout enough capacity to absorb the increase without moving replicas.
    final var capacity = Math.max(before.brokerCapacity(), updated.peakLoadOn(initial));
    final var desired = updated.toDesiredZone(initial.brokers(), capacity, rf);

    // when
    final var result = incremental.planWithStats(initial, desired);

    // then
    assertThat(result.placement()).isEqualTo(initial.placement());
    PlacementInvariants.assertValidPlacement(result.placement(), desired);
  }

  @Property
  void shouldMoveOnlyTheChangedTenantWhenAnyReplicaWouldRelieveTheOverload(
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 1, max = 12) final int otherPartitions,
      @ForAll @IntRange(min = 0, max = 5) final int extraBrokers) {
    // given — every partition starts on the same RF brokers, with RF spare brokers available.
    final var workload =
        PlacementWorkload.fromSpecs(
            List.of(new TenantSpec(1.0, otherPartitions), new TenantSpec(0.5, 1)));
    final var hosts = bareNodes(rf);
    final var brokers = bareNodes(2 * rf + extraBrokers);
    final var capacity = otherPartitions + 0.5;
    final var placement = incremental.planFromScratch(workload.toDesiredZone(hosts, capacity, rf));
    final var initial = new ZoneState(brokers, workload.shares(), placement);
    // All moves now score equally. An unrestricted search would move the first tenant instead.
    final var changed = workload.tenantAt(1);
    final var desired = workload.withDoubledShare(changed).toDesiredZone(brokers, capacity, rf);

    // when
    final var target = incremental.plan(initial, desired);

    // then
    PlacementInvariants.assertValidPlacement(target, desired);
    assertThat(target.hostsOf(new PartitionId(changed, 1))).doesNotContainAnyElementsOf(hosts);
    assertThat(target.copiedReplicasFrom(placement)).isEqualTo(rf);
  }

  @Property
  void shouldRepairShareIncreaseOverloadOrReportNoPlanFound(
      @ForAll("multiTenantWorkloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 1, max = 6) final int extraBrokers) {
    // given
    final var brokerCount = rf + extraBrokers;
    final var initial = placeInitially(workload.zoneWithHeadroom(brokerCount, rf));
    final var loads = PlacementInvariants.loadsOf(initial);
    final var heaviest = loads.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
    final var updated = workload.withDoubledShare(tenantOnBroker(initial, heaviest.getKey()));

    // The old layout must fit, and neither the largest replica nor the average load may rule
    // out a repair. Pick a capacity between that floor and the new peak to force a move.
    final var minimumCapacity = Math.max(updated.maxShare(), updated.totalLoad(rf) / brokerCount);
    final var floor = Math.max(heaviest.getValue(), minimumCapacity);
    final var newPeak = updated.peakLoadOn(initial);
    final var capacity = (floor + newPeak) / 2.0;
    Assume.that(PlacementInvariants.exceedsCapacity(newPeak, capacity));
    final var desired = updated.toDesiredZone(initial.brokers(), capacity, rf);

    // when / then
    try {
      final var target = incremental.plan(initial, desired);
      PlacementInvariants.assertValidPlacement(target, desired);
      assertThat(target).isNotEqualTo(initial.placement());
    } catch (final InfeasiblePlacementException expected) {
      assertThat(expected.reason()).isEqualTo(Reason.NO_PLAN_FOUND);
    }
  }

  @Property
  void shouldPopulateAddedBrokersAndNeverEmptyPopulatedBrokersOnScaleOut(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 4) final int addedBrokers,
      @ForAll final boolean lowLoad) {
    // given — place tenants sequentially to start from a less-balanced layout than fresh greedy
    final var oldBrokerCount = rf + extraBrokers;
    final var oldBrokers = bareNodes(oldBrokerCount);
    final var normalCapacity = workload.capacityWithOneMaxShareHeadroom(oldBrokerCount, rf);
    // At low load the balance tolerances can already be met while new brokers are empty.
    final var capacity = lowLoad ? normalCapacity * 25.0 : normalCapacity;
    final var current = workload.placeSequentially(incremental, oldBrokers, rf);
    final var initialLoads = PlacementInvariants.loadsOf(current);

    final var scaledDesired =
        workload.toDesiredZone(bareNodes(oldBrokerCount + addedBrokers), capacity, rf);

    // when
    final var target = incremental.plan(current, scaledDesired);

    // then
    PlacementInvariants.assertValidPlacement(target, scaledDesired);
    PlacementInvariants.assertCovered(target, scaledDesired);

    final var loads = PlacementInvariants.loadsOf(target, scaledDesired);
    for (final var entry : initialLoads.entrySet()) {
      if (entry.getValue() > 0.0) {
        assertThat(loads.get(entry.getKey()))
            .as("populated broker %s must not be emptied on scale-out", entry.getKey())
            .isPositive();
      }
    }
  }

  @Property
  void shouldRehomeDisplacedReplicasWithOneMaxShareOfHeadroom(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 2, max = 7) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 2) final int removedCount,
      @ForAll @IntRange(min = 0, max = 9) final int firstRemovedIndex) {
    // given
    final var oldBrokerCount = rf + extraBrokers;
    final var remaining = brokersWithout(oldBrokerCount, firstRemovedIndex, removedCount);
    // Size for the smaller zone so the displaced replicas have room on the remaining brokers.
    final var capacity = workload.capacityWithOneMaxShareHeadroom(remaining.size(), rf);
    final var initial =
        placeInitially(workload.toDesiredZone(bareNodes(oldBrokerCount), capacity, rf));
    final var desired = workload.toDesiredZone(remaining, capacity, rf);

    // when
    final var target = incremental.plan(initial, desired);

    // then
    PlacementInvariants.assertValidPlacement(target, desired);
    PlacementInvariants.assertCovered(target, desired);
  }

  private ZoneState placeInitially(final DesiredZone desired) {
    return desired.toState(incremental.plan(ZoneState.empty(), desired));
  }

  private static DesiredZone shuffleInputs(final DesiredZone desired, final long seed) {
    // Preserve the shuffled order until DesiredZone normalizes its inputs.
    final var random = new Random(seed);
    final var shares = new LinkedHashMap<String, Double>();
    for (final var tenant : shuffled(desired.tenantShares().keySet(), random)) {
      shares.put(tenant, desired.tenantShares().get(tenant));
    }
    return new DesiredZone(
        shuffled(desired.brokers(), random),
        desired.brokerCapacity(),
        desired.replicationFactor(),
        shares,
        shuffled(desired.partitions(), random));
  }

  private static <T> Set<T> shuffled(final Set<T> values, final Random random) {
    final var list = new ArrayList<>(values);
    Collections.shuffle(list, random);
    return new LinkedHashSet<>(list);
  }

  private static String tenantOnBroker(final ZoneState state, final MemberId broker) {
    return state.placement().assignments().entrySet().stream()
        .filter(entry -> entry.getValue().contains(broker))
        .map(entry -> entry.getKey().group())
        .findFirst()
        .orElseThrow();
  }

  @Provide
  Arbitrary<PlacementWorkload> workloads() {
    return tenantSpecs(1, 10).map(PlacementWorkload::fromSpecs);
  }

  @Provide
  Arbitrary<PlacementWorkload> initialWorkloads() {
    return tenantSpecs(1, 8).map(PlacementWorkload::fromSpecs);
  }

  @Provide
  Arbitrary<PlacementWorkload> multiTenantWorkloads() {
    return tenantSpecs(2, 10).map(PlacementWorkload::fromSpecs);
  }

  @Provide
  Arbitrary<List<TenantSpec>> tenantChanges() {
    return tenantSpecs(1, 3);
  }

  private static Arbitrary<List<TenantSpec>> tenantSpecs(final int minSize, final int maxSize) {
    final var shares = Arbitraries.doubles().between(0.1, 100.0);
    final var partitionCounts = Arbitraries.of(1, 3, 6, 12);
    return Combinators.combine(shares, partitionCounts)
        .as(TenantSpec::new)
        .list()
        .ofMinSize(minSize)
        .ofMaxSize(maxSize);
  }

  private static Set<MemberId> brokersWithout(
      final int totalBrokers, final int startIndex, final int removedCount) {
    final var remaining = new HashSet<>(bareNodes(totalBrokers));
    for (int i = 0; i < removedCount; i++) {
      remaining.remove(MemberId.from((startIndex + i) % totalBrokers));
    }
    return remaining;
  }
}
