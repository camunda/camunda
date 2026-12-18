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
import org.junit.jupiter.api.Test;

final class PlacementStrategyTest {

  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  @Test
  void shouldSkipTheLeastLoadedBrokerWhenItAlreadyHostsThePartition() {
    // given
    final var light = new PartitionId("light", 1);
    final var heavy = new PartitionId("heavy", 1);
    final var shares = Map.of("light", 1L, "heavy", 8L);
    final var current =
        new ZoneState(
            brokers(4),
            shares,
            new ZonePlacement(
                Map.of(
                    light, Set.of(MemberId.from(0), MemberId.from(3)),
                    heavy, Set.of(MemberId.from(1), MemberId.from(2)))));
    final var desired = new DesiredZone(brokers(3), 10L, 2, shares, Set.of(light, heavy));

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertThat(target.hostsOf(light)).containsExactlyInAnyOrder(MemberId.from(0), MemberId.from(1));
    assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(1);
  }

  @Test
  void shouldMatchFullGreedyOnInitialPlacement() {
    // given
    final var brokers = brokers(6);
    final var shares = Map.of("t1", 8L, "t2", 4L, "t3", 2L, "t4", 1L);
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
    final var sharesA = new LinkedHashMap<String, Long>();
    sharesA.put("alpha", 4L);
    sharesA.put("beta", 2L);
    sharesA.put("gamma", 8L);

    final var desiredA =
        new DesiredZone(
            new LinkedHashSet<>(brokerList), 40L, 3, sharesA, new LinkedHashSet<>(partitionList));

    final var rng = new Random(12345L);
    Collections.shuffle(brokerList, rng);
    Collections.shuffle(partitionList, rng);
    final var sharesB = new LinkedHashMap<String, Long>();
    sharesB.put("gamma", 8L);
    sharesB.put("alpha", 4L);
    sharesB.put("beta", 2L);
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

  @Test
  void shouldNeverMoveExistingReplicasOnTenantAdd() {
    // given
    final var brokers = brokers(6);
    final var initialShares = Map.of("t1", 8L, "t2", 2L);
    final var initialPartitions = new LinkedHashSet<PartitionId>();
    initialPartitions.addAll(partitionsOf("t1", 3));
    initialPartitions.addAll(partitionsOf("t2", 3));
    final var initialDesired = new DesiredZone(brokers, 40L, 3, initialShares, initialPartitions);
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var currentState = initialDesired.toState(initialPlacement);

    final var nextShares = Map.of("t1", 8L, "t2", 2L, "t3", 4L);
    final var nextPartitions = new LinkedHashSet<>(initialPartitions);
    nextPartitions.addAll(partitionsOf("t3", 4));
    final var nextDesired = new DesiredZone(brokers, 40L, 3, nextShares, nextPartitions);

    // when
    final var target = incremental.plan(currentState, nextDesired);

    // then
    assertValidPlacement(target, nextDesired);
    for (final PartitionId existing : initialPartitions) {
      assertThat(target.hostsOf(existing))
          .as("existing partition %s must not move on tenant add", existing)
          .isEqualTo(initialPlacement.hostsOf(existing));
    }
    assertThat(target.copiedReplicasFrom(initialPlacement)).isEqualTo(4 * 3);
  }

  @Test
  void shouldFailExplicitlyWithoutMovingExistingOnFragmentedTenantAdd() {
    // given — total spare capacity is 6 across 3 brokers (2 each), which could hold a share-3
    // replica if existing share-4 replicas were consolidated, but tenant add must never shuffle.
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var brokers = Set.of(b0, b1, b2);
    final var p0 = new PartitionId("a", 1);
    final var p1 = new PartitionId("a", 2);
    final var p2 = new PartitionId("a", 3);
    final var currentPlacement =
        new ZonePlacement(Map.of(p0, Set.of(b0), p1, Set.of(b1), p2, Set.of(b2)));
    final var current = new ZoneState(brokers, Map.of("a", 4L), currentPlacement);

    final var newPartition = new PartitionId("b", 1);
    final var desired =
        new DesiredZone(brokers, 6L, 1, Map.of("a", 4L, "b", 3L), Set.of(p0, p1, p2, newPartition));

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
    final var shares = Map.of("keep", 4L, "drop", 6L);
    final var allPartitions = new LinkedHashSet<PartitionId>();
    allPartitions.addAll(partitionsOf("keep", 3));
    allPartitions.addAll(partitionsOf("drop", 3));
    final var initialDesired = new DesiredZone(brokers, 40L, 2, shares, allPartitions);
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);

    final var desired =
        new DesiredZone(brokers, 40L, 2, Map.of("keep", 4L), partitionsOf("keep", 3));

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertValidPlacement(target, desired);
    assertThat(target.copiedReplicasFrom(initialPlacement)).isZero();
    for (final PartitionId partitionId : partitionsOf("keep", 3)) {
      assertThat(target.hostsOf(partitionId)).isEqualTo(initialPlacement.hostsOf(partitionId));
    }
  }

  @Test
  void shouldMakeZeroMovesWhenShareChangeStillFits() {
    // given
    final var brokers = brokers(6);
    final var initialDesired =
        new DesiredZone(
            brokers, 50L, 2, Map.of("t1", 2L, "t2", 4L), partitionsOf("t1", 3, "t2", 3));
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);

    final var desired =
        new DesiredZone(brokers, 50L, 2, Map.of("t1", 6L, "t2", 4L), initialDesired.partitions());

    // when
    final var result = incremental.planWithStats(current, desired);

    // then
    assertThat(result.placement()).isEqualTo(initialPlacement);
    assertThat(result.candidateEvaluations()).isZero();
    assertValidPlacement(result.placement(), desired);
  }

  @Test
  void shouldRepairShareIncreaseUsingChangedTenantAloneWhenPossible() {
    // given — b0 overflows after "changed" doubles 4 -> 8; moving one replica of "changed" to b2
    // resolves the overload without touching tenant "other".
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var brokers = Set.of(b0, b1, b2);
    final var c1 = new PartitionId("changed", 1);
    final var o1 = new PartitionId("other", 1);
    final var o2 = new PartitionId("other", 2);
    final var currentPlacement =
        new ZonePlacement(Map.of(c1, Set.of(b0, b1), o1, Set.of(b0, b1), o2, Set.of(b1, b2)));
    final var current =
        new ZoneState(brokers, Map.of("changed", 4L, "other", 4L), currentPlacement);

    final var desired =
        new DesiredZone(brokers, 12L, 2, Map.of("changed", 8L, "other", 4L), Set.of(c1, o1, o2));

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertValidPlacement(target, desired);
    assertThat(target.hostsOf(o1)).isEqualTo(currentPlacement.hostsOf(o1));
    assertThat(target.hostsOf(o2)).isEqualTo(currentPlacement.hostsOf(o2));
    assertThat(target.copiedReplicasFrom(currentPlacement)).isEqualTo(1);
  }

  @Test
  void shouldFallbackToUnrestrictedRepairFromOriginalStateWhenLocalRepairGetsStuck() {
    // given — local-only repair moves c-1 (b0 -> b2) then gets stuck on b1 (c-2 cannot fit on b0
    // or b2). Restarting unrestricted from original moves only o-1 and o-2 to b2, leaving c-1 and
    // c-2 on their original brokers.
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var brokers = Set.of(b0, b1, b2);
    final var c1 = new PartitionId("changed", 1);
    final var c2 = new PartitionId("changed", 2);
    final var o1 = new PartitionId("otherA", 1);
    final var o2 = new PartitionId("otherB", 1);
    final var o3 = new PartitionId("otherC", 1);
    final var currentPlacement =
        new ZonePlacement(
            Map.of(
                c1, Set.of(b0),
                o1, Set.of(b0),
                c2, Set.of(b1),
                o2, Set.of(b1),
                o3, Set.of(b2)));
    final var current =
        new ZoneState(
            brokers,
            Map.of("changed", 4L, "otherA", 4L, "otherB", 3L, "otherC", 1L),
            currentPlacement);

    final var desired =
        new DesiredZone(
            brokers,
            10L,
            1,
            Map.of("changed", 8L, "otherA", 4L, "otherB", 3L, "otherC", 1L),
            Set.of(c1, c2, o1, o2, o3));

    // when
    final var target = incremental.plan(current, desired);

    // then — proves fallback restarted from original instead of keeping local partial move of c-1
    assertValidPlacement(target, desired);
    assertThat(target.hostsOf(c1)).containsExactly(b0);
    assertThat(target.hostsOf(c2)).containsExactly(b1);
    assertThat(target.hostsOf(o1)).containsExactly(b2);
    assertThat(target.hostsOf(o2)).containsExactly(b2);
    assertThat(target.copiedReplicasFrom(currentPlacement)).isEqualTo(2);
  }

  @Test
  void shouldBalanceAfterRemovalWithOnlyTwoExtraCopies() {
    // given — loads [5,1,1,1]; rehoming alone leaves [5,2,1] instead of [3,3,2].
    final var layout = new java.util.LinkedHashMap<PartitionId, Set<MemberId>>();
    for (int i = 1; i <= 8; i++) {
      layout.put(new PartitionId("tenant", i), Set.of(MemberId.from(Math.max(0, i - 5))));
    }
    final var current = new ZoneState(brokers(4), Map.of("tenant", 1L), new ZonePlacement(layout));
    final var desired = new DesiredZone(brokers(3), 6L, 1, current.tenantShares(), layout.keySet());

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertValidPlacement(target, desired);
    assertThat(
            PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired)
                .values())
        .containsExactlyInAnyOrder(3L, 3L, 2L);
    assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(3);
  }

  @Test
  void shouldOnlyMoveDisplacedReplicasWhenRehomingAlreadyBalancesTheZone() {
    // given
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var b3 = MemberId.from(3);
    final var initialDesired =
        new DesiredZone(
            Set.of(b0, b1, b2, b3),
            40L,
            1,
            Map.of("t1", 4L, "t2", 4L),
            partitionsOf("t1", 6, "t2", 6));
    final var initialPlacement = incremental.plan(ZoneState.empty(), initialDesired);
    final var current = initialDesired.toState(initialPlacement);

    final var desired =
        new DesiredZone(
            Set.of(b0, b1, b2), 40L, 1, initialDesired.tenantShares(), initialDesired.partitions());

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertValidPlacement(target, desired);
    int expectedDisplaced = 0;
    for (final PartitionId partitionId : desired.partitions()) {
      final Set<MemberId> oldHosts = initialPlacement.hostsOf(partitionId);
      if (oldHosts.contains(b3)) {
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
    // given — removing b3 leaves loads [6, 7, 4] with capacity 9; displaced h1 (share 6) cannot fit
    // directly without shifting existing replicas. With budget=0, incremental repair exhausts
    // immediately and falls back to full greedy, which packs [9, 7, 7] <= 9.
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var b3 = MemberId.from(3);
    final var m1 = new PartitionId("med", 1);
    final var m2 = new PartitionId("med", 2);
    final var l1 = new PartitionId("small", 1);
    final var l2 = new PartitionId("small", 2);
    final var l3 = new PartitionId("small", 3);
    final var h1 = new PartitionId("big", 1);
    final var current =
        new ZoneState(
            Set.of(b0, b1, b2, b3),
            Map.of("big", 6L, "med", 4L, "small", 3L),
            new ZonePlacement(
                Map.of(
                    l1, Set.of(b0),
                    l2, Set.of(b0),
                    m1, Set.of(b1),
                    l3, Set.of(b1),
                    m2, Set.of(b2),
                    h1, Set.of(b3))));
    final var desired =
        new DesiredZone(
            Set.of(b0, b1, b2),
            9L,
            1,
            Map.of("big", 6L, "med", 4L, "small", 3L),
            Set.of(l1, l2, l3, m1, m2, h1));
    final var zeroBudgetStrategy = new IncrementalPlacementStrategy(0L);

    // when
    final var result = zeroBudgetStrategy.planWithStats(current, desired);

    // then — incremental repair hit budget=0 on broker removal and fell back to valid full greedy
    assertThat(result.usedFullFallback()).isTrue();
    assertThat(result.budgetExhausted()).isTrue();
    assertValidPlacement(result.placement(), desired);
  }

  @Test
  void shouldPopulateAllAddedBrokersOnMultipleBrokerAdditionsAtLowLoad() {
    // given — 6 brokers at ~3% utilization; adding 3 brokers already passes peak & variance
    // tolerances without moves, yet coverage requires populating all 3 new brokers.
    final var oldBrokers = brokers(6);
    final var shares = Map.of("t1", 1L, "t2", 2L, "t3", 4L);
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
    for (final MemberId added : Set.of(MemberId.from(6), MemberId.from(7), MemberId.from(8))) {
      assertThat(loads.get(added)).as("added broker %s must be populated", added).isPositive();
    }
    assertThat(target.copiedReplicasFrom(initialPlacement))
        .isLessThan(
            incremental.planFromScratch(scaledDesired).copiedReplicasFrom(initialPlacement));
  }

  @Test
  void shouldNeverTradeEmptyBrokersOnSparseScaleOut() {
    // given — 2 replicas total across 2 brokers; adding 2 more brokers must make 0 moves.
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var b3 = MemberId.from(3);
    final var p1 = new PartitionId("t1", 1);
    final var p2 = new PartitionId("t2", 1);
    final var currentPlacement = new ZonePlacement(Map.of(p1, Set.of(b0), p2, Set.of(b1)));
    final var current = new ZoneState(Set.of(b0, b1), Map.of("t1", 8L, "t2", 4L), currentPlacement);
    final var desired =
        new DesiredZone(Set.of(b0, b1, b2, b3), 20L, 1, Map.of("t1", 8L, "t2", 4L), Set.of(p1, p2));

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertThat(target).isEqualTo(currentPlacement);
    assertValidPlacement(target, desired);
  }

  @Test
  void shouldPopulateAddedBrokerWithoutEmptyingSingleReplicaHeavyBroker() {
    // given — b0 has 1 heavy replica (10), b1 has 2 light replicas (1 + 1 = 2); adding b2 must
    // move a light replica from b1 to b2 rather than emptying b0.
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var heavy = new PartitionId("heavy", 1);
    final var light1 = new PartitionId("light", 1);
    final var light2 = new PartitionId("light", 2);
    final var currentPlacement =
        new ZonePlacement(Map.of(heavy, Set.of(b0), light1, Set.of(b1), light2, Set.of(b1)));
    final var current =
        new ZoneState(Set.of(b0, b1), Map.of("heavy", 10L, "light", 1L), currentPlacement);
    final var desired =
        new DesiredZone(
            Set.of(b0, b1, b2),
            20L,
            1,
            Map.of("heavy", 10L, "light", 1L),
            Set.of(heavy, light1, light2));

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertValidPlacement(target, desired);
    assertThat(target.hostsOf(heavy)).containsExactly(b0);
    final var loads =
        PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired);
    assertThat(loads.get(b0)).isEqualTo(10L);
    assertThat(loads.get(b1)).isEqualTo(1L);
    assertThat(loads.get(b2)).isEqualTo(1L);
  }

  @Test
  void shouldPrioritizeNewlyAddedEmptyBrokerOverPreexistingEmptyBrokerOnTies() {
    // given — b0 holds 2 replicas, b1 is preexisting empty (lower MemberId), b2 is newly added.
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var p1 = new PartitionId("t", 1);
    final var p2 = new PartitionId("t", 2);
    final var currentPlacement = new ZonePlacement(Map.of(p1, Set.of(b0), p2, Set.of(b0)));
    final var current = new ZoneState(Set.of(b0, b1), Map.of("t", 5L), currentPlacement);
    final var desired =
        new DesiredZone(Set.of(b0, b1, b2), 20L, 1, Map.of("t", 5L), Set.of(p1, p2));

    // when
    final var target = incremental.plan(current, desired);

    // then
    assertValidPlacement(target, desired);
    final var loads =
        PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired);
    assertThat(loads.get(b0)).isEqualTo(5L);
    assertThat(loads.get(b1)).isZero();
    assertThat(loads.get(b2)).isEqualTo(5L);
  }

  @Test
  void shouldStopBestEffortWhenStuckInBalance() {
    // given — indivisible shares where no single move has positive gain after b2 gets one small(5).
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var big = new PartitionId("big", 1);
    final var small1 = new PartitionId("small", 1);
    final var small2 = new PartitionId("small", 2);
    final var currentPlacement =
        new ZonePlacement(Map.of(big, Set.of(b0), small1, Set.of(b1), small2, Set.of(b1)));
    final var current =
        new ZoneState(Set.of(b0, b1), Map.of("big", 9L, "small", 5L), currentPlacement);
    final var desired =
        new DesiredZone(
            Set.of(b0, b1, b2),
            10L,
            1,
            Map.of("big", 9L, "small", 5L),
            Set.of(big, small1, small2));

    // when
    final var target = incremental.plan(current, desired);

    // then — b2 gets one small(5), loads become [9, 5, 5], no further positive move exists
    assertValidPlacement(target, desired);
    final var loads =
        PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired);
    assertThat(loads.get(b0)).isEqualTo(9L);
    assertThat(loads.get(b1)).isEqualTo(5L);
    assertThat(loads.get(b2)).isEqualTo(5L);
  }

  @Test
  void shouldSupportMixedRfMultiZoneIndependentPlanning() {
    // given — Zone A (16 brokers, RF=2) and Zone B (8 brokers, RF=1) planned independently
    final var zoneABrokers = zonedBrokers("zone-a", 16);
    final var zoneBBrokers = zonedBrokers("zone-b", 8);
    final var shares = Map.of("t1", 8L, "t2", 4L, "t3", 2L, "t4", 1L);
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

  @Test
  void shouldReportProvenInfeasibilityDistinctly() {
    // given — fewer brokers than RF
    final var tooFewBrokers =
        new DesiredZone(brokers(2), 100L, 3, Map.of("t1", 1L), partitionsOf("t1", 1));
    // single share > broker capacity
    final var shareTooBig =
        new DesiredZone(brokers(3), 10L, 2, Map.of("t1", 11L), partitionsOf("t1", 1));
    // total load > total zone capacity
    final var totalTooBig =
        new DesiredZone(brokers(3), 10L, 2, Map.of("t1", 6L), partitionsOf("t1", 3));

    // when / then
    for (final DesiredZone infeasible : List.of(tooFewBrokers, shareTooBig, totalTooBig)) {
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
    // given — overloaded share change with tiny candidate budget (1 evaluation < 3 partitions)
    final var b0 = MemberId.from(0);
    final var b1 = MemberId.from(1);
    final var b2 = MemberId.from(2);
    final var brokers = Set.of(b0, b1, b2);
    final var c1 = new PartitionId("changed", 1);
    final var c2 = new PartitionId("changed", 2);
    final var o1 = new PartitionId("other", 1);
    final var currentPlacement =
        new ZonePlacement(Map.of(c1, Set.of(b0), c2, Set.of(b0), o1, Set.of(b1)));
    final var current =
        new ZoneState(brokers, Map.of("changed", 4L, "other", 4L), currentPlacement);
    final var desired =
        new DesiredZone(brokers, 10L, 1, Map.of("changed", 8L, "other", 4L), Set.of(c1, c2, o1));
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
    final var shares = Map.of("t1", 4L);
    final var partitions = partitionsOf("t1", 20);
    final var initialDesired = new DesiredZone(oldBrokers, 20L, 1, shares, partitions);
    final var current = initialDesired.toState(incremental.plan(ZoneState.empty(), initialDesired));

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
    final var shares = Map.of("t1", 4L);
    final var partitions = partitionsOf("t1", 8);
    final var initialDesired = new DesiredZone(oldBrokers, 20L, 1, shares, partitions);
    final var current = initialDesired.toState(incremental.plan(ZoneState.empty(), initialDesired));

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

    assertThatThrownBy(() -> new DesiredZone(brokers, 0L, 1, Map.of("t1", 1L), partitions))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DesiredZone(brokers, 10L, 0, Map.of("t1", 1L), partitions))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DesiredZone(brokers, 10L, 1, Map.of("t1", 0L), partitions))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new DesiredZone(brokers, 10L, 1, Map.of(), partitions))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new ZoneState(
                    Set.of(MemberId.from(0)),
                    Map.of("t1", 1L),
                    new ZonePlacement(Map.of(new PartitionId("t1", 1), Set.of(MemberId.from(99))))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new IncrementalPlacementStrategy(-1L))
        .isInstanceOf(IllegalArgumentException.class);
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
        .allSatisfy(load -> assertThat(load).isLessThanOrEqualTo(desired.brokerCapacity()));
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
}
