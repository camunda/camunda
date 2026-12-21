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
import io.camunda.zeebe.dynamic.config.impl.placement.InfeasiblePlacementException.Reason;
import io.camunda.zeebe.dynamic.config.impl.placement.PlacementWorkload.TenantSpec;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

/** Property-based tests checking hard invariants and behavioral contracts across random inputs. */
final class PlacementStrategyPropertyTest {

  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  @Property(tries = 100)
  void shouldSatisfyInvariantsAndCoverageForInitialPlacement(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 8) final int extraBrokers) {
    // given
    final var brokerCount = rf + extraBrokers;
    final var capacity = workload.capacityWithOneMaxShareHeadroom(brokerCount, rf);
    final var desired = workload.toDesiredZone(bareNodes(brokerCount), capacity, rf);

    // when
    final var fromScratch = incremental.planFromScratch(desired);
    final var fromEmpty = incremental.plan(ZoneState.empty(), desired);

    // then
    assertHardInvariants(fromScratch, desired);
    assertCovered(fromScratch, desired);
    assertThat(fromEmpty).isEqualTo(fromScratch);
  }

  @Property(tries = 100)
  void shouldNeverMoveExistingReplicasOnTenantAdd(
      @ForAll("initialWorkloads") final PlacementWorkload initialWorkload,
      @ForAll("addedTenants") final List<TenantSpec> addedTenants,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers) {
    // given
    final var brokerCount = rf + extraBrokers;
    final var brokers = bareNodes(brokerCount);
    final var combined = initialWorkload.addTenants(addedTenants);
    final var capacity = combined.capacityWithOneMaxShareHeadroom(brokerCount, rf);
    final var initialDesired = initialWorkload.toDesiredZone(brokers, capacity, rf);
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);
    final var nextDesired = combined.toDesiredZone(brokers, capacity, rf);

    // when
    final var target = incremental.plan(current, nextDesired);

    // then
    assertHardInvariants(target, nextDesired);
    for (final var existing : initialWorkload.partitions()) {
      assertThat(target.hostsOf(existing)).isEqualTo(initialPlacement.hostsOf(existing));
    }
  }

  @Property(tries = 100)
  void shouldMakeZeroMovesWhenShareIncreaseStillFits(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 0, max = 100) final int tenantIndex) {
    // given
    final var brokerCount = rf + extraBrokers;
    final var brokers = bareNodes(brokerCount);
    final var baseCapacity = workload.capacityWithOneMaxShareHeadroom(brokerCount, rf);
    final var initialDesired = workload.toDesiredZone(brokers, baseCapacity, rf);
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);

    final var updated = workload.withDoubledShare(workload.tenantAt(tenantIndex));
    final var peakAfterChange =
        PlacementSupport.maxLoad(
            PlacementSupport.computeLoads(
                new ZoneState(brokers, updated.shares(), initialPlacement)));
    final var desired = updated.toDesiredZone(brokers, Math.max(baseCapacity, peakAfterChange), rf);

    // when
    final var target = incremental.plan(initialDesired.toState(initialPlacement), desired);

    // then
    assertThat(target).isEqualTo(initialPlacement);
    assertHardInvariants(target, desired);
  }

  @Property(tries = 100)
  void shouldRepairShareIncreaseOverloadOrReportNoPlanFound(
      @ForAll("multiTenantWorkloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 1, max = 6) final int extraBrokers) {
    // given
    final var brokerCount = rf + extraBrokers;
    final var brokers = bareNodes(brokerCount);
    final var initialCapacity = workload.capacityWithOneMaxShareHeadroom(brokerCount, rf);
    final var initialDesired = workload.toDesiredZone(brokers, initialCapacity, rf);
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);

    final var initialLoads = PlacementSupport.computeLoads(initialPlacement, initialDesired);
    final var initialPeak = PlacementSupport.maxLoad(initialLoads);
    final var heaviestBroker =
        initialLoads.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
    final var changedTenant =
        initialPlacement.assignments().entrySet().stream()
            .filter(entry -> entry.getValue().contains(heaviestBroker))
            .map(entry -> entry.getKey().group())
            .findFirst()
            .orElseThrow();

    final var updated = workload.withDoubledShare(changedTenant);
    final var peakAfterChange =
        PlacementSupport.maxLoad(
            PlacementSupport.computeLoads(
                new ZoneState(brokers, updated.shares(), initialPlacement)));
    final var lowerBound = Math.max(updated.maxShare(), updated.totalLoad(rf) / brokerCount);
    final var capacityFloor = Math.max(initialPeak, lowerBound);
    Assume.that(peakAfterChange > capacityFloor);

    final var targetCapacity = (capacityFloor + peakAfterChange) / 2.0;
    Assume.that(PlacementSupport.exceedsCapacity(peakAfterChange, targetCapacity));

    final var current = initialDesired.toState(initialPlacement);
    final var desired = updated.toDesiredZone(brokers, targetCapacity, rf);

    // when / then
    try {
      final var target = incremental.plan(current, desired);
      assertHardInvariants(target, desired);
      assertThat(target).isNotEqualTo(initialPlacement);
    } catch (final InfeasiblePlacementException expected) {
      assertThat(expected.reason()).isEqualTo(Reason.NO_PLAN_FOUND);
    }
  }

  @Property(tries = 100)
  void shouldPopulateAddedBrokersAndNeverEmptyPopulatedBrokersOnScaleOut(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 0, max = 6) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 4) final int addedBrokers,
      @ForAll final boolean lowLoad) {
    // given — place tenants sequentially to start from a less-balanced layout than fresh greedy
    final var oldBrokerCount = rf + extraBrokers;
    final var oldBrokers = bareNodes(oldBrokerCount);
    final var minCap = workload.capacityWithOneMaxShareHeadroom(oldBrokerCount, rf);
    final var capacity = lowLoad ? minCap * 25.0 : minCap;
    final var initialPlacement = workload.placeSequentially(incremental, oldBrokers, rf);
    final var current = new ZoneState(oldBrokers, workload.shares(), initialPlacement);
    final var initialLoads = PlacementSupport.computeLoads(current);

    final var scaledDesired =
        workload.toDesiredZone(bareNodes(oldBrokerCount + addedBrokers), capacity, rf);

    // when
    final var target = incremental.plan(current, scaledDesired);

    // then
    assertHardInvariants(target, scaledDesired);
    assertCovered(target, scaledDesired);

    final var loads = PlacementSupport.computeLoads(target, scaledDesired);
    for (final var entry : initialLoads.entrySet()) {
      if (entry.getValue() > 0.0) {
        assertThat(loads.get(entry.getKey()))
            .as("populated broker %s must not be emptied on scale-out", entry.getKey())
            .isPositive();
      }
    }
  }

  @Property(tries = 100)
  void shouldRehomeDisplacedReplicasWithOneMaxShareOfHeadroom(
      @ForAll("workloads") final PlacementWorkload workload,
      @ForAll @IntRange(min = 1, max = 3) final int rf,
      @ForAll @IntRange(min = 2, max = 7) final int extraBrokers,
      @ForAll @IntRange(min = 1, max = 2) final int removedCount,
      @ForAll @IntRange(min = 0, max = 9) final int firstRemovedIndex) {
    // given
    final var oldBrokerCount = rf + extraBrokers;
    final var newBrokerCount = oldBrokerCount - removedCount;
    final var capacity = workload.capacityWithOneMaxShareHeadroom(newBrokerCount, rf);
    final var initialDesired = workload.toDesiredZone(bareNodes(oldBrokerCount), capacity, rf);
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);

    final var remainingBrokers = brokersWithout(oldBrokerCount, firstRemovedIndex, removedCount);
    final var desired = workload.toDesiredZone(remainingBrokers, capacity, rf);

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertHardInvariants(target, desired);
    assertCovered(target, desired);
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
  Arbitrary<List<TenantSpec>> addedTenants() {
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

  private static void assertHardInvariants(
      final ZonePlacement placement, final DesiredZone desired) {
    assertThat(placement.assignments().keySet()).isEqualTo(desired.partitions());
    for (final var entry : placement.assignments().entrySet()) {
      assertThat(entry.getValue())
          .hasSize(desired.replicationFactor())
          .isSubsetOf(desired.brokers());
    }
    final var loads = PlacementSupport.computeLoads(placement, desired);
    assertThat(loads.values())
        .allSatisfy(
            load ->
                assertThat(PlacementSupport.exceedsCapacity(load, desired.brokerCapacity()))
                    .isFalse());
  }

  private static void assertCovered(final ZonePlacement placement, final DesiredZone desired) {
    final var loads = PlacementSupport.computeLoads(placement, desired);
    assertThat(PlacementSupport.nonEmptyBrokerCount(loads))
        .isGreaterThanOrEqualTo(PlacementSupport.requiredPopulatedBrokers(desired));
  }

  private static Set<MemberId> brokersWithout(
      final int totalBrokers, final int startIndex, final int removedCount) {
    final var removed = new HashSet<Integer>(removedCount);
    for (int i = 0; i < removedCount; i++) {
      removed.add((startIndex + i) % totalBrokers);
    }
    final var remaining = new HashSet<MemberId>(totalBrokers - removedCount);
    for (int i = 0; i < totalBrokers; i++) {
      if (!removed.contains(i)) {
        remaining.add(MemberId.from(i));
      }
    }
    return remaining;
  }
}
