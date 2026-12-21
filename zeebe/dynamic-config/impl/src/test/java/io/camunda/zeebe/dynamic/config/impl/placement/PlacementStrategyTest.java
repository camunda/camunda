/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.dynamic.config.impl.placement.InfeasiblePlacementException.Reason;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

final class PlacementStrategyTest {

  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  private static Broker broker(final int id, final PartitionId... partitions) {
    return new Broker(MemberId.from(id), Set.of(partitions));
  }

  private static ZoneState zone(final Map<String, Double> shares, final Broker... brokers) {
    final var members = new LinkedHashSet<MemberId>();
    final var hosts = new LinkedHashMap<PartitionId, Set<MemberId>>();
    for (final var broker : brokers) {
      if (!members.add(broker.id())) {
        throw new IllegalArgumentException("Duplicate broker " + broker.id());
      }
      for (final var partition : broker.partitions()) {
        hosts.computeIfAbsent(partition, ignored -> new LinkedHashSet<>()).add(broker.id());
      }
    }
    return new ZoneState(members, shares, new ZonePlacement(hosts));
  }

  private static DesiredZone resize(
      final ZoneState current,
      final int brokerCount,
      final double capacity,
      final int replicationFactor) {
    return new DesiredZone(
        brokers(brokerCount),
        capacity,
        replicationFactor,
        current.tenantShares(),
        current.placement().assignments().keySet());
  }

  private static void assertBrokerLoads(
      final ZonePlacement placement, final DesiredZone desired, final double... expected) {
    final var loads =
        PlacementSupport.computeLoads(desired.brokers(), placement.assignments(), desired);
    assertThat(loads).hasSize(expected.length);
    for (int i = 0; i < expected.length; i++) {
      assertThat(loads.get(MemberId.from(i))).as("load on broker %d", i).isEqualTo(expected[i]);
    }
  }

  private static void assertValidPlacement(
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
        .allSatisfy(
            load ->
                assertThat(PlacementSupport.exceedsCapacity(load, desired.brokerCapacity()))
                    .isFalse());
  }

  private static Set<MemberId> brokers(final int count) {
    final var set = new LinkedHashSet<MemberId>(count);
    for (int i = 0; i < count; i++) {
      set.add(MemberId.from(i));
    }
    return set;
  }

  private static Set<MemberId> zonedBrokers(final String zone, final int count) {
    final var set = new LinkedHashSet<MemberId>(count);
    for (int i = 0; i < count; i++) {
      set.add(MemberId.from(zone, i));
    }
    return set;
  }

  private static Set<PartitionId> partitionsOf(final String tenant, final int count) {
    final var set = new LinkedHashSet<PartitionId>(count);
    for (int i = 1; i <= count; i++) {
      set.add(new PartitionId(tenant, i));
    }
    return set;
  }

  private static Set<PartitionId> partitionsOf(
      final String tenantA, final int countA, final String tenantB, final int countB) {
    final var set = new LinkedHashSet<PartitionId>(countA + countB);
    set.addAll(partitionsOf(tenantA, countA));
    set.addAll(partitionsOf(tenantB, countB));
    return set;
  }

  @Nested
  class ReplicaSelection {
    @Test
    void shouldSupportFractionalSharesAndBrokerCapacity() {
      // given
      final var shares = Map.of("a", 0.5, "b", 1.25);
      final var brokers = brokers(3);
      final var desired =
          new DesiredZone(
              brokers, 2.0, 2, shares, Set.of(new PartitionId("a", 1), new PartitionId("b", 1)));

      // when
      final var target = incremental.planFromScratch(desired);

      // then
      assertValidPlacement(target, desired);
    }

    @Test
    void shouldTreatExactCapacityFitAsFittingDespiteFloatingPointRounding() {
      // given — 0.1 + 0.2 is 0.30000000000000004 in binary floating point
      final var shares = Map.of("a", 0.1, "b", 0.2);
      final var desired =
          new DesiredZone(
              brokers(1), 0.3, 1, shares, Set.of(new PartitionId("a", 1), new PartitionId("b", 1)));

      // when
      final var target = incremental.planFromScratch(desired);

      // then
      assertValidPlacement(target, desired);
    }

    @Test
    void shouldTreatTotalCapacityAtFloatingPointBoundaryAsFeasible() {
      // given — 3 brokers × 1.5999999999999999 is 4.7999999999999997,
      // while the exact decimal total load is 4.8.
      final var desired =
          new DesiredZone(
              brokers(3),
              1.5999999999999999,
              2,
              Map.of("a", 0.2, "b", 0.1),
              partitionsOf("a", 6, "b", 12));

      // when
      final var target = incremental.planFromScratch(desired);

      // then
      assertValidPlacement(target, desired);
    }

    @Test
    void shouldSkipTheLeastLoadedBrokerWhenItAlreadyHostsThePartition() {
      // given
      final var light = new PartitionId("light", 1);
      final var heavy = new PartitionId("heavy", 1);
      final var shares = Map.of("light", 1.0, "heavy", 8.0);
      final var current =
          zone(shares, broker(0, light), broker(1, heavy), broker(2, heavy), broker(3, light));
      final var desired = resize(current, 3, 10, 2);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertThat(target.hostsOf(light))
          .containsExactlyInAnyOrder(MemberId.from(0), MemberId.from(1));
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(1);
    }

    @Test
    void shouldMatchFullGreedyOnInitialPlacement() {
      // given
      final var brokers = brokers(6);
      final var shares = Map.of("t1", 8.0, "t2", 4.0, "t3", 2.0, "t4", 1.0);
      final var partitions = new LinkedHashSet<PartitionId>();
      partitions.addAll(partitionsOf("t1", 3));
      partitions.addAll(partitionsOf("t2", 3));
      partitions.addAll(partitionsOf("t3", 3));
      partitions.addAll(partitionsOf("t4", 3));
      final var desired = new DesiredZone(brokers, 50L, 3, shares, partitions);

      // when
      final var fullTarget = incremental.planFromScratch(desired);
      final var incResult = incremental.planWithStats(ZoneState.empty(), desired);

      // then
      assertThat(incResult.placement()).isEqualTo(fullTarget);
      assertThat(incResult.candidateEvaluations()).isZero();
      assertThat(incResult.budgetExhausted()).isFalse();
      assertThat(incResult.usedFullFallback()).isFalse();
      assertValidPlacement(incResult.placement(), desired);
    }

    @Test
    void shouldBeDeterministicRegardlessOfInputIterationOrder() {
      // given
      final var brokerList = new ArrayList<>(brokers(9));
      final var partitionList = new ArrayList<PartitionId>();
      partitionList.addAll(partitionsOf("alpha", 4));
      partitionList.addAll(partitionsOf("beta", 4));
      partitionList.addAll(partitionsOf("gamma", 4));
      final var sharesA = new LinkedHashMap<String, Double>();
      sharesA.put("alpha", 4.0);
      sharesA.put("beta", 2.0);
      sharesA.put("gamma", 8.0);

      final var desiredA =
          new DesiredZone(
              new LinkedHashSet<>(brokerList), 40L, 3, sharesA, new LinkedHashSet<>(partitionList));

      final var rng = new Random(12345L);
      Collections.shuffle(brokerList, rng);
      Collections.shuffle(partitionList, rng);
      final var sharesB = new LinkedHashMap<String, Double>();
      sharesB.put("gamma", 8.0);
      sharesB.put("alpha", 4.0);
      sharesB.put("beta", 2.0);
      final var desiredB =
          new DesiredZone(
              new LinkedHashSet<>(brokerList), 40L, 3, sharesB, new LinkedHashSet<>(partitionList));

      // when
      final var initialA = incremental.plan(ZoneState.empty(), desiredA);
      final var initialB = incremental.plan(ZoneState.empty(), desiredB);
      final var fullA = incremental.planFromScratch(desiredA);
      final var fullB = incremental.planFromScratch(desiredB);

      // then
      assertThat(initialA).isEqualTo(initialB);
      assertThat(fullA).isEqualTo(fullB);
    }
  }

  @Nested
  class TenantChanges {
    @Test
    void shouldNeverMoveExistingReplicasOnTenantAdd() {
      // given
      final var brokers = brokers(6);
      final var initialShares = Map.of("t1", 8.0, "t2", 2.0);
      final var initialPartitions = new LinkedHashSet<PartitionId>();
      initialPartitions.addAll(partitionsOf("t1", 3));
      initialPartitions.addAll(partitionsOf("t2", 3));
      final var initialDesired = new DesiredZone(brokers, 40L, 3, initialShares, initialPartitions);
      final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
      final var currentState = initialDesired.toState(initialPlacement);

      final var nextShares = Map.of("t1", 8.0, "t2", 2.0, "t3", 4.0);
      final var nextPartitions = new LinkedHashSet<>(initialPartitions);
      nextPartitions.addAll(partitionsOf("t3", 4));
      final var nextDesired = new DesiredZone(brokers, 40L, 3, nextShares, nextPartitions);

      // when
      final var target = incremental.plan(currentState, nextDesired);

      // then
      assertValidPlacement(target, nextDesired);
      for (final var existing : initialPartitions) {
        assertThat(target.hostsOf(existing))
            .as("existing partition %s must not move on tenant add", existing)
            .isEqualTo(initialPlacement.hostsOf(existing));
      }
      assertThat(target.copiedReplicasFrom(initialPlacement)).isEqualTo(4 * 3);
    }

    @Test
    void shouldFailExplicitlyWithoutMovingExistingOnFragmentedTenantAdd() {
      // given — each broker has two spare units. Moving a replica would free four.
      final var current =
          zone(
              Map.of("existing", 2.0),
              broker(0, new PartitionId("existing", 1), new PartitionId("existing", 2)),
              broker(1, new PartitionId("existing", 3), new PartitionId("existing", 4)),
              broker(2, new PartitionId("existing", 5), new PartitionId("existing", 6)));
      final var desired =
          new DesiredZone(
              current.brokers(),
              6L,
              1,
              Map.of("existing", 2.0, "new", 3.0),
              partitionsOf("existing", 6, "new", 1));

      // when / then
      assertThatThrownBy(() -> incremental.plan(current, desired))
          .isInstanceOf(InfeasiblePlacementException.class)
          .hasMessageStartingWith("No valid placement plan found:")
          .extracting(e -> ((InfeasiblePlacementException) e).reason())
          .isEqualTo(Reason.NO_PLAN_FOUND);
    }

    @Test
    void shouldDropRemovedTenantPartitionsWithoutMovingRemaining() {
      // given
      final var brokers = brokers(4);
      final var shares = Map.of("keep", 4.0, "drop", 6.0);
      final var allPartitions = new LinkedHashSet<PartitionId>();
      allPartitions.addAll(partitionsOf("keep", 3));
      allPartitions.addAll(partitionsOf("drop", 3));
      final var initialDesired = new DesiredZone(brokers, 40L, 2, shares, allPartitions);
      final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
      final var current = initialDesired.toState(initialPlacement);

      final var desired =
          new DesiredZone(brokers, 40.0, 2, Map.of("keep", 4.0), partitionsOf("keep", 3));

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      assertThat(target.copiedReplicasFrom(initialPlacement)).isZero();
      for (final var partitionId : partitionsOf("keep", 3)) {
        assertThat(target.hostsOf(partitionId)).isEqualTo(initialPlacement.hostsOf(partitionId));
      }
    }

    @Test
    void shouldMakeZeroMovesWhenShareChangeStillFits() {
      // given
      final var brokers = brokers(6);
      final var initialDesired =
          new DesiredZone(
              brokers, 50.0, 2, Map.of("t1", 2.0, "t2", 4.0), partitionsOf("t1", 3, "t2", 3));
      final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
      final var current = initialDesired.toState(initialPlacement);

      final var desired =
          new DesiredZone(
              brokers, 50.0, 2, Map.of("t1", 6.0, "t2", 4.0), initialDesired.partitions());

      // when
      final var result = incremental.planWithStats(current, desired);

      // then
      assertThat(result.placement()).isEqualTo(initialPlacement);
      assertThat(result.candidateEvaluations()).isZero();
      assertValidPlacement(result.placement(), desired);
    }

    @Test
    void shouldRepairShareIncreaseUsingChangedTenantAloneWhenPossible() {
      // given — doubling the share overloads broker 1: [12, 16, 4] with capacity 12.
      final var changed = new PartitionId("changed", 1);
      final var first = new PartitionId("other", 1);
      final var second = new PartitionId("other", 2);
      final var current =
          zone(
              Map.of("changed", 4.0, "other", 4.0),
              broker(0, changed, first),
              broker(1, changed, first, second),
              broker(2, second));
      final var desired =
          new DesiredZone(
              current.brokers(),
              12L,
              2,
              Map.of("changed", 8.0, "other", 4.0),
              Set.of(changed, first, second));

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      assertThat(target.hostsOf(changed))
          .containsExactlyInAnyOrder(MemberId.from(0), MemberId.from(2));
      assertThat(target.hostsOf(first)).isEqualTo(current.placement().hostsOf(first));
      assertThat(target.hostsOf(second)).isEqualTo(current.placement().hostsOf(second));
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(1);
    }

    @Test
    void shouldFallbackToUnrestrictedRepairFromOriginalStateWhenLocalRepairGetsStuck() {
      // given — loads become [12, 11, 1]. Broker 2 can take one changed replica, but not both.
      final var first = new PartitionId("changed", 1);
      final var second = new PartitionId("changed", 2);
      final var a = new PartitionId("otherA", 1);
      final var b = new PartitionId("otherB", 1);
      final var c = new PartitionId("otherC", 1);
      final var current =
          zone(
              Map.of("changed", 4.0, "otherA", 4.0, "otherB", 3.0, "otherC", 1.0),
              broker(0, first, a),
              broker(1, second, b),
              broker(2, c));
      final var desired =
          new DesiredZone(
              current.brokers(),
              10L,
              1,
              Map.of("changed", 8.0, "otherA", 4.0, "otherB", 3.0, "otherC", 1.0),
              current.placement().assignments().keySet());

      // when
      final var target = incremental.plan(current, desired);

      // then — discard the partial repair and move the two smaller replicas instead.
      assertValidPlacement(target, desired);
      assertThat(target.hostsOf(first)).containsExactly(MemberId.from(0));
      assertThat(target.hostsOf(second)).containsExactly(MemberId.from(1));
      assertThat(target.hostsOf(a)).containsExactly(MemberId.from(2));
      assertThat(target.hostsOf(b)).containsExactly(MemberId.from(2));
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(2);
    }
  }

  @Nested
  class BrokerRemoval {
    @Test
    void shouldBalanceAfterRemovalWithOnlyTwoExtraCopies() {
      // given — loads [5,1,1,1]; rehoming alone leaves [5,2,1] instead of [3,3,2].
      final var current =
          zone(
              Map.of("tenant", 1.0),
              new Broker(MemberId.from(0), partitionsOf("tenant", 5)),
              broker(1, new PartitionId("tenant", 6)),
              broker(2, new PartitionId("tenant", 7)),
              broker(3, new PartitionId("tenant", 8)));
      final var desired = resize(current, 3, 6, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      assertThat(
              PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired)
                  .values())
          .containsExactlyInAnyOrder(3.0, 3.0, 2.0);
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(3);
    }

    @Test
    void shouldOnlyMoveDisplacedReplicasWhenRehomingAlreadyBalancesTheZone() {
      // given
      final var initialDesired =
          new DesiredZone(
              brokers(4), 40.0, 1, Map.of("t1", 4.0, "t2", 4.0), partitionsOf("t1", 6, "t2", 6));
      final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
      final var current = initialDesired.toState(initialPlacement);
      final var removedBroker = MemberId.from(3);
      final var desired = resize(current, 3, 40, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      int expectedDisplaced = 0;
      for (final var partitionId : desired.partitions()) {
        final var oldHosts = initialPlacement.hostsOf(partitionId);
        if (oldHosts.contains(removedBroker)) {
          expectedDisplaced++;
        } else {
          assertThat(target.hostsOf(partitionId))
              .as("non-displaced partition %s should stay put", partitionId)
              .isEqualTo(oldHosts);
        }
      }
      assertThat(target.copiedReplicasFrom(initialPlacement)).isEqualTo(expectedDisplaced);
    }

    @Test
    void shouldUseFullGreedyFallbackForBrokerRemovalWhenRepairCannotResolve() {
      // given — after broker 3 leaves, no broker has six free units for the displaced replica.
      final var current =
          zone(
              Map.of("big", 6.0, "med", 4.0, "small", 3.0),
              broker(0, new PartitionId("small", 1), new PartitionId("small", 2)),
              broker(1, new PartitionId("med", 1), new PartitionId("small", 3)),
              broker(2, new PartitionId("med", 2)),
              broker(3, new PartitionId("big", 1)));
      final var desired = resize(current, 3, 9, 1);
      final var zeroBudgetStrategy = new IncrementalPlacementStrategy(0L);

      // when
      final var result = zeroBudgetStrategy.planWithStats(current, desired);

      // then — incremental repair hit budget=0 on broker removal and fell back to valid full greedy
      assertThat(result.usedFullFallback()).isTrue();
      assertThat(result.budgetExhausted()).isTrue();
      assertValidPlacement(result.placement(), desired);
    }
  }

  @Nested
  class BrokerAddition {
    @Test
    void shouldPopulateAllAddedBrokersOnMultipleBrokerAdditionsAtLowLoad() {
      // given — 6 brokers at ~3% utilization; adding 3 brokers already passes peak & variance
      // tolerances without moves, yet coverage requires populating all 3 new brokers.
      final var oldBrokers = brokers(6);
      final var shares = Map.of("t1", 1.0, "t2", 2.0, "t3", 4.0);
      final var partitions = new LinkedHashSet<PartitionId>();
      partitions.addAll(partitionsOf("t1", 4));
      partitions.addAll(partitionsOf("t2", 4));
      partitions.addAll(partitionsOf("t3", 4));
      final var initialDesired = new DesiredZone(oldBrokers, 500L, 3, shares, partitions);
      final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
      final var current = initialDesired.toState(initialPlacement);

      final var scaledBrokers = brokers(9);
      final var scaledDesired = new DesiredZone(scaledBrokers, 500L, 3, shares, partitions);

      // when
      final var target = incremental.plan(current, scaledDesired);

      // then
      assertValidPlacement(target, scaledDesired);
      final var loads =
          PlacementSupport.computeLoads(scaledBrokers, target.assignments(), scaledDesired);
      for (final var added : Set.of(MemberId.from(6), MemberId.from(7), MemberId.from(8))) {
        assertThat(loads.get(added)).as("added broker %s must be populated", added).isPositive();
      }
      assertThat(target.copiedReplicasFrom(initialPlacement))
          .isLessThan(
              incremental.planFromScratch(scaledDesired).copiedReplicasFrom(initialPlacement));
    }

    @Test
    void shouldNeverTradeEmptyBrokersOnSparseScaleOut() {
      // given — redistributing two replicas across four brokers cannot improve coverage.
      final var current =
          zone(
              Map.of("t1", 8.0, "t2", 4.0),
              broker(0, new PartitionId("t1", 1)),
              broker(1, new PartitionId("t2", 1)));
      final var desired = resize(current, 4, 20, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertThat(target).isEqualTo(current.placement());
      assertValidPlacement(target, desired);
    }

    @Test
    void shouldPopulateAddedBrokerWithoutEmptyingSingleReplicaHeavyBroker() {
      // given
      final var heavy = new PartitionId("heavy", 1);
      final var current =
          zone(
              Map.of("heavy", 10.0, "light", 1.0),
              broker(0, heavy),
              broker(1, new PartitionId("light", 1), new PartitionId("light", 2)));
      final var desired = resize(current, 3, 20, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      assertThat(target.hostsOf(heavy)).containsExactly(MemberId.from(0));
      assertBrokerLoads(target, desired, 10, 1, 1);
    }

    @Test
    void shouldPrioritizeNewlyAddedEmptyBrokerOverPreexistingEmptyBrokerOnTies() {
      // given — broker 1 was already empty; broker 2 is new.
      final var current =
          zone(
              Map.of("t", 5.0),
              broker(0, new PartitionId("t", 1), new PartitionId("t", 2)),
              broker(1));
      final var desired = resize(current, 3, 20, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      assertBrokerLoads(target, desired, 5, 0, 5);
    }

    @Test
    void shouldStopBestEffortWhenStuckInBalance() {
      // given
      final var current =
          zone(
              Map.of("big", 9.0, "small", 5.0),
              broker(0, new PartitionId("big", 1)),
              broker(1, new PartitionId("small", 1), new PartitionId("small", 2)));
      final var desired = resize(current, 3, 10, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then — b2 gets one small(5), loads become [9, 5, 5], no further positive move exists
      assertValidPlacement(target, desired);
      assertBrokerLoads(target, desired, 9, 5, 5);
    }

    @Test
    void shouldSupportMixedRfMultiZoneIndependentPlanning() {
      // given — Zone A (16 brokers, RF=2) and Zone B (8 brokers, RF=1) planned independently
      final var zoneABrokers = zonedBrokers("zone-a", 16);
      final var zoneBBrokers = zonedBrokers("zone-b", 8);
      final var shares = Map.of("t1", 8.0, "t2", 4.0, "t3", 2.0, "t4", 1.0);
      final var partitions = new LinkedHashSet<PartitionId>();
      partitions.addAll(partitionsOf("t1", 6));
      partitions.addAll(partitionsOf("t2", 6));
      partitions.addAll(partitionsOf("t3", 6));
      partitions.addAll(partitionsOf("t4", 6));

      final var zoneADesired1 = new DesiredZone(zoneABrokers, 40L, 2, shares, partitions);
      final var zoneBDesired1 = new DesiredZone(zoneBBrokers, 40L, 1, shares, partitions);
      final var zoneAState1 =
          zoneADesired1.toState(incremental.plan(ZoneState.empty(), zoneADesired1));
      final var zoneBState1 =
          zoneBDesired1.toState(incremental.plan(ZoneState.empty(), zoneBDesired1));

      // when — scale out Zone A (+2 brokers) and Zone B (+1 broker) independently
      final var zoneADesired2 =
          new DesiredZone(zonedBrokers("zone-a", 18), 40L, 2, shares, partitions);
      final var zoneBDesired2 =
          new DesiredZone(zonedBrokers("zone-b", 9), 40L, 1, shares, partitions);
      final var zoneATarget2 = incremental.plan(zoneAState1, zoneADesired2);
      final var zoneBTarget2 = incremental.plan(zoneBState1, zoneBDesired2);

      // then
      assertValidPlacement(zoneATarget2, zoneADesired2);
      assertValidPlacement(zoneBTarget2, zoneBDesired2);
      final var loadsA =
          PlacementSupport.computeLoads(
              zoneADesired2.brokers(), zoneATarget2.assignments(), zoneADesired2);
      final var loadsB =
          PlacementSupport.computeLoads(
              zoneBDesired2.brokers(), zoneBTarget2.assignments(), zoneBDesired2);
      assertThat(loadsA.values()).allSatisfy(load -> assertThat(load).isPositive());
      assertThat(loadsB.values()).allSatisfy(load -> assertThat(load).isPositive());
    }
  }

  @Nested
  class PlanningFailuresAndBudgets {
    @Test
    void shouldReportProvenInfeasibilityDistinctly() {
      // given — fewer brokers than RF
      final var tooFewBrokers =
          new DesiredZone(brokers(2), 100.0, 3, Map.of("t1", 1.0), partitionsOf("t1", 1));
      // single share > broker capacity
      final var shareTooBig =
          new DesiredZone(brokers(3), 10.0, 2, Map.of("t1", 11.0), partitionsOf("t1", 1));
      // total load > total zone capacity
      final var totalTooBig =
          new DesiredZone(brokers(3), 10.0, 2, Map.of("t1", 6.0), partitionsOf("t1", 3));

      // when / then
      for (final var infeasible : List.of(tooFewBrokers, shareTooBig, totalTooBig)) {
        assertThatThrownBy(() -> incremental.plan(ZoneState.empty(), infeasible))
            .isInstanceOf(InfeasiblePlacementException.class)
            .hasMessageStartingWith("Infeasible placement:")
            .extracting(e -> ((InfeasiblePlacementException) e).reason())
            .isEqualTo(Reason.PROVEN_INFEASIBLE);
        assertThatThrownBy(() -> incremental.planFromScratch(infeasible))
            .isInstanceOf(InfeasiblePlacementException.class)
            .hasMessageStartingWith("Infeasible placement:")
            .extracting(e -> ((InfeasiblePlacementException) e).reason())
            .isEqualTo(Reason.PROVEN_INFEASIBLE);
      }
    }

    @Test
    void shouldReportSearchBudgetExhaustedDistinctlyOnShareChange() {
      // given — one evaluation is insufficient to scan both changed partitions.
      final var current =
          zone(
              Map.of("changed", 4.0, "other", 4.0),
              broker(0, new PartitionId("changed", 1), new PartitionId("changed", 2)),
              broker(1, new PartitionId("other", 1)),
              broker(2));
      final var desired =
          new DesiredZone(
              current.brokers(),
              10L,
              1,
              Map.of("changed", 8.0, "other", 4.0),
              current.placement().assignments().keySet());
      final var tinyBudgetStrategy = new IncrementalPlacementStrategy(1L);

      // when / then — no broker change => no full fallback, distinctly reports search exhaustion
      assertThatThrownBy(() -> tinyBudgetStrategy.plan(current, desired))
          .isInstanceOf(InfeasiblePlacementException.class)
          .hasMessageStartingWith("Search budget exhausted:")
          .extracting(e -> ((InfeasiblePlacementException) e).reason())
          .isEqualTo(Reason.SEARCH_EXHAUSTED);
    }

    @Test
    void shouldStopWithFeasibleCoveredTargetWhenBudgetExhaustsAfterCoverage() {
      // given — A single scan can populate the new broker but cannot give it four replicas.
      final var oldBrokers = brokers(4);
      final var shares = Map.of("t1", 4.0);
      final var partitions = partitionsOf("t1", 20);
      final var initialDesired = new DesiredZone(oldBrokers, 20L, 1, shares, partitions);
      final var current =
          initialDesired.toState(incremental.plan(ZoneState.empty(), initialDesired));

      final var scaledDesired = new DesiredZone(brokers(5), 20L, 1, shares, partitions);
      final var oneStepBudget = new IncrementalPlacementStrategy(20L);

      // when
      final var result = oneStepBudget.planWithStats(current, scaledDesired);

      // then — feasible and covered, so stops cleanly without falling back to full greedy
      assertThat(result.budgetExhausted()).isTrue();
      assertThat(result.usedFullFallback()).isFalse();
      assertThat(result.candidateEvaluations()).isEqualTo(20L);
      assertValidPlacement(result.placement(), scaledDesired);
      final var loads =
          PlacementSupport.computeLoads(
              scaledDesired.brokers(), result.placement().assignments(), scaledDesired);
      assertThat(loads.get(MemberId.from(4))).isPositive();
    }

    @Test
    void shouldFallbackToFullGreedyWhenScaleOutBudgetExhaustsBeforeCoverage() {
      // given — budget = 0 on scale-out means coverage cannot be achieved by incremental search
      final var oldBrokers = brokers(4);
      final var shares = Map.of("t1", 4.0);
      final var partitions = partitionsOf("t1", 8);
      final var initialDesired = new DesiredZone(oldBrokers, 20L, 1, shares, partitions);
      final var current =
          initialDesired.toState(incremental.plan(ZoneState.empty(), initialDesired));

      final var scaledDesired = new DesiredZone(brokers(5), 20L, 1, shares, partitions);
      final var zeroBudget = new IncrementalPlacementStrategy(0L);

      // when
      final var result = zeroBudget.planWithStats(current, scaledDesired);

      // then — coverage is mandatory, so broker-change fallback produces a valid covered placement
      assertThat(result.budgetExhausted()).isTrue();
      assertThat(result.usedFullFallback()).isTrue();
      assertValidPlacement(result.placement(), scaledDesired);
      final var loads =
          PlacementSupport.computeLoads(
              scaledDesired.brokers(), result.placement().assignments(), scaledDesired);
      assertThat(loads.get(MemberId.from(4))).isPositive();
    }

    @Test
    void shouldRejectInvalidInputs() {
      final var brokers = brokers(3);
      final var partitions = partitionsOf("t1", 1);

      assertThatThrownBy(() -> new DesiredZone(brokers, 0.0, 1, Map.of("t1", 1.0), partitions))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new DesiredZone(brokers, 10.0, 0, Map.of("t1", 1.0), partitions))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new DesiredZone(brokers, 10.0, 1, Map.of("t1", 0.0), partitions))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new DesiredZone(brokers, 10L, 1, Map.of(), partitions))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(
              () ->
                  new ZoneState(
                      Set.of(MemberId.from(0)),
                      Map.of("t1", 1.0),
                      new ZonePlacement(
                          Map.of(new PartitionId("t1", 1), Set.of(MemberId.from(99))))))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> new IncrementalPlacementStrategy(-1L))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  private record Broker(MemberId id, Set<PartitionId> partitions) {}
}
