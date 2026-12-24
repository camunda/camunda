/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static io.camunda.zeebe.dynamic.config.util.PhysicalTenantFixtures.partitionsOf;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.ZONE_A;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.ZONE_B;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.bareNodes;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.zonedNodes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.dynamic.config.impl.placement.InfeasiblePlacementException.Reason;
import io.camunda.zeebe.dynamic.config.util.RoundRobinPartitionDistributor;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

final class PlacementStrategyTest {

  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  private static Broker broker(final int id, final PartitionId... partitions) {
    return new Broker(MemberId.from(id), Set.of(partitions));
  }

  private static ZoneState zone(final Map<String, Double> shares, final Broker... brokers) {
    final var members = new HashSet<MemberId>();
    final var hosts = new HashMap<PartitionId, Set<MemberId>>();
    for (final var broker : brokers) {
      if (!members.add(broker.id())) {
        throw new IllegalArgumentException("Duplicate broker " + broker.id());
      }
      for (final var partition : broker.partitions()) {
        hosts.computeIfAbsent(partition, ignored -> new HashSet<>()).add(broker.id());
      }
    }
    return new ZoneState(members, shares, new ZonePlacement(hosts));
  }

  private static ZoneState zoneWithUnitLoads(final int... loads) {
    final var brokers = new Broker[loads.length];
    int partitionId = 1;
    for (int i = 0; i < loads.length; i++) {
      final var partitions = new HashSet<PartitionId>();
      for (int j = 0; j < loads[i]; j++) {
        partitions.add(new PartitionId("tenant", partitionId++));
      }
      brokers[i] = new Broker(MemberId.from(i), partitions);
    }
    return zone(Map.of("tenant", 1.0), brokers);
  }

  private static DesiredZone resize(
      final ZoneState current,
      final int brokerCount,
      final double capacity,
      final int replicationFactor) {
    return new DesiredZone(
        bareNodes(brokerCount),
        capacity,
        replicationFactor,
        current.tenantShares(),
        current.placement().assignments().keySet());
  }

  private static void assertValidPlacement(
      final ZonePlacement placement, final DesiredZone desired) {
    PlacementInvariants.assertValidPlacement(placement, desired);
  }

  @Nested
  class ReplicaSelection {
    @Test
    void shouldTreatExactCapacityFitAsFittingDespiteFloatingPointRounding() {
      // given — 0.1 + 0.2 is 0.30000000000000004 in binary floating point
      final var shares = Map.of("a", 0.1, "b", 0.2);
      final var desired =
          new DesiredZone(
              bareNodes(1),
              0.3,
              1,
              shares,
              Set.of(new PartitionId("a", 1), new PartitionId("b", 1)));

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
              bareNodes(3),
              1.5999999999999999,
              2,
              Map.of("a", 0.2, "b", 0.1),
              partitionsOf(Map.of("a", 6, "b", 12)));

      // when
      final var target = incremental.planFromScratch(desired);

      // then
      assertValidPlacement(target, desired);
    }

    @Test
    void shouldRehomeReplicaToDistinctBrokerWithMinimalCopies() {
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
      assertValidPlacement(target, desired);
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(1);
    }
  }

  @Nested
  class TenantChanges {
    @Test
    void shouldMakeRoomForNewTenantWithOneRepairMove() {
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
              partitionsOf(Map.of("existing", 6, "new", 1)));

      // when
      final var target = incremental.plan(current, desired);

      // then — one new replica and one relocation
      assertValidPlacement(target, desired);
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(2);
    }

    @Test
    void shouldRejectTenantAdditionWhenNoRepairMoveFits() {
      // given — aggregate capacity is sufficient, but no two replicas fit together.
      final var current =
          zone(
              Map.of("existing", 6.0),
              broker(0, new PartitionId("existing", 1)),
              broker(1, new PartitionId("existing", 2)));
      final var desired =
          new DesiredZone(
              current.brokers(),
              10L,
              1,
              Map.of("existing", 6.0, "new", 7.0),
              partitionsOf(Map.of("existing", 2, "new", 1)));

      // when / then
      assertThatThrownBy(() -> incremental.plan(current, desired))
          .isInstanceOf(InfeasiblePlacementException.class)
          .hasMessageStartingWith("No valid placement plan found:")
          .hasMessageContaining("PartitionId[group=new, number=1]")
          .hasMessageContaining("share 7.0")
          .extracting(e -> ((InfeasiblePlacementException) e).reason())
          .isEqualTo(Reason.NO_PLAN_FOUND);
      assertThatThrownBy(() -> new IncrementalPlacementStrategy(0L).plan(current, desired))
          .isInstanceOf(InfeasiblePlacementException.class)
          .hasMessageStartingWith("Search budget exhausted:")
          .hasMessageContaining("PartitionId[group=new, number=1]")
          .hasMessageContaining("share 7.0")
          .extracting(e -> ((InfeasiblePlacementException) e).reason())
          .isEqualTo(Reason.SEARCH_EXHAUSTED);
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
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(2);
    }
  }

  @Nested
  class BrokerRemoval {
    @Test
    void shouldBalanceAfterRemovalWithOnlyTwoExtraCopies() {
      // given — loads [5,1,1,1]; rehoming alone leaves [5,2,1] instead of [3,3,2].
      final var current = zoneWithUnitLoads(5, 1, 1, 1);
      final var desired = resize(current, 3, 6, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      assertThat(PlacementInvariants.loadsOf(target, desired).values())
          .containsExactlyInAnyOrder(3.0, 3.0, 2.0);
      assertThat(target.copiedReplicasFrom(current.placement())).isEqualTo(3);
    }

    @Test
    void shouldOnlyMoveDisplacedReplicasWhenRehomingAlreadyBalancesTheZone() {
      // given
      final var initialDesired =
          new DesiredZone(
              bareNodes(4),
              40.0,
              1,
              Map.of("t1", 4.0, "t2", 4.0),
              partitionsOf(Map.of("t1", 6, "t2", 6)));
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
      assertValidPlacement(result.placement(), desired);
    }
  }

  @Nested
  class BrokerAddition {
    @Test
    void shouldPlanBrokerAdditionFromRoundRobinInitialLayout() {
      // given — the existing zone was distributed by the standard round-robin distributor
      final var oldBrokers = bareNodes(4);
      final var shares = Map.of("t1", 4.0, "t2", 2.0, "t3", 1.0);
      final var partitions = partitionsOf(Map.of("t1", 3, "t2", 3, "t3", 3));
      final var distribution =
          new RoundRobinPartitionDistributor()
              .distributePartitions(oldBrokers, partitions.stream().sorted().toList(), 2);
      final var current = new ZoneState(oldBrokers, shares, new ZonePlacement(distribution));
      final var desired = new DesiredZone(bareNodes(5), 12.0, 2, shares, partitions);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      final var loads = PlacementInvariants.loadsOf(target, desired);
      assertThat(loads.values()).allSatisfy(load -> assertThat(load).isPositive());
    }

    @Test
    void shouldCoverThreeBrokersDespiteRoundingAfterReplicaTrimming() {
      // given — removing three shares of 0.1 leaves a positive residual load on broker 1.
      final var first = new PartitionId("tenant", 1);
      final var second = new PartitionId("tenant", 2);
      final var third = new PartitionId("tenant", 3);
      final var current =
          zone(
              Map.of("tenant", 0.1),
              broker(0, first, second),
              broker(1, first, second, third),
              broker(2, third));
      final var desired = resize(current, 4, 10, 1);

      // when
      final var target = incremental.plan(current, desired);

      // then
      assertValidPlacement(target, desired);
      PlacementInvariants.assertCovered(target, desired);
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
    void shouldSupportMixedRfMultiZoneIndependentPlanning() {
      // given — Zone A (16 brokers, RF=2) and Zone B (8 brokers, RF=1) planned independently
      final var zoneABrokers = zonedNodes(ZONE_A, 16);
      final var zoneBBrokers = zonedNodes(ZONE_B, 8);
      final var shares = Map.of("t1", 8.0, "t2", 4.0, "t3", 2.0, "t4", 1.0);
      final var partitions = partitionsOf(Map.of("t1", 6, "t2", 6, "t3", 6, "t4", 6));

      final var zoneADesired1 = new DesiredZone(zoneABrokers, 40L, 2, shares, partitions);
      final var zoneBDesired1 = new DesiredZone(zoneBBrokers, 40L, 1, shares, partitions);
      final var zoneAState1 =
          zoneADesired1.toState(incremental.plan(ZoneState.empty(), zoneADesired1));
      final var zoneBState1 =
          zoneBDesired1.toState(incremental.plan(ZoneState.empty(), zoneBDesired1));

      // when — scale out Zone A (+2 brokers) and Zone B (+1 broker) independently
      final var zoneADesired2 = new DesiredZone(zonedNodes(ZONE_A, 18), 40L, 2, shares, partitions);
      final var zoneBDesired2 = new DesiredZone(zonedNodes(ZONE_B, 9), 40L, 1, shares, partitions);
      final var zoneATarget2 = incremental.plan(zoneAState1, zoneADesired2);
      final var zoneBTarget2 = incremental.plan(zoneBState1, zoneBDesired2);

      // then
      assertValidPlacement(zoneATarget2, zoneADesired2);
      assertValidPlacement(zoneBTarget2, zoneBDesired2);
      final var loadsA = PlacementInvariants.loadsOf(zoneATarget2, zoneADesired2);
      final var loadsB = PlacementInvariants.loadsOf(zoneBTarget2, zoneBDesired2);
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
          new DesiredZone(bareNodes(2), 100.0, 3, Map.of("t1", 1.0), partitionsOf("t1", 1));
      // single share > broker capacity
      final var shareTooBig =
          new DesiredZone(bareNodes(3), 10.0, 2, Map.of("t1", 11.0), partitionsOf("t1", 1));
      // total load > total zone capacity
      final var totalTooBig =
          new DesiredZone(bareNodes(3), 10.0, 2, Map.of("t1", 6.0), partitionsOf("t1", 3));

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
    void shouldDistinguishExhaustedSearchFromNoPlanWhenFullFallbackAlsoFails() {
      // given — three replicas of size 6 cannot fit on two brokers of capacity 10,
      // even though the total load fits.
      final var current =
          zone(
              Map.of("tenant", 6.0),
              broker(0, new PartitionId("tenant", 1)),
              broker(1, new PartitionId("tenant", 2)),
              broker(2, new PartitionId("tenant", 3)));
      final var desired = resize(current, 2, 10, 1);
      final var zeroBudget = new IncrementalPlacementStrategy(0L);

      // when / then
      assertThatThrownBy(() -> zeroBudget.plan(current, desired))
          .isInstanceOf(InfeasiblePlacementException.class)
          .extracting(e -> ((InfeasiblePlacementException) e).reason())
          .isEqualTo(Reason.SEARCH_EXHAUSTED);
      assertThatThrownBy(() -> incremental.plan(current, desired))
          .isInstanceOf(InfeasiblePlacementException.class)
          .extracting(e -> ((InfeasiblePlacementException) e).reason())
          .isEqualTo(Reason.NO_PLAN_FOUND);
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
      final var oldBrokers = bareNodes(4);
      final var shares = Map.of("t1", 4.0);
      final var partitions = partitionsOf("t1", 20);
      final var initialDesired = new DesiredZone(oldBrokers, 20L, 1, shares, partitions);
      final var current =
          initialDesired.toState(incremental.plan(ZoneState.empty(), initialDesired));

      final var scaledDesired = new DesiredZone(bareNodes(5), 20L, 1, shares, partitions);
      final var oneStepBudget = new IncrementalPlacementStrategy(20L);

      // when
      final var result = oneStepBudget.planWithStats(current, scaledDesired);

      // then — feasible and covered, so stops cleanly without falling back to full greedy
      assertThat(result.budgetExhausted()).isTrue();
      assertThat(result.usedFullFallback()).isFalse();
      assertValidPlacement(result.placement(), scaledDesired);
      final var loads = PlacementInvariants.loadsOf(result.placement(), scaledDesired);
      assertThat(loads.get(MemberId.from(4))).isPositive();
    }

    @Test
    void shouldFallbackToFullGreedyWhenScaleOutBudgetExhaustsBeforeCoverage() {
      // given — budget = 0 on scale-out means coverage cannot be achieved by incremental search
      final var oldBrokers = bareNodes(4);
      final var shares = Map.of("t1", 4.0);
      final var partitions = partitionsOf("t1", 8);
      final var initialDesired = new DesiredZone(oldBrokers, 20L, 1, shares, partitions);
      final var current =
          initialDesired.toState(incremental.plan(ZoneState.empty(), initialDesired));

      final var scaledDesired = new DesiredZone(bareNodes(5), 20L, 1, shares, partitions);
      final var zeroBudget = new IncrementalPlacementStrategy(0L);

      // when
      final var result = zeroBudget.planWithStats(current, scaledDesired);

      // then — coverage is mandatory, so broker-change fallback produces a valid covered placement
      assertThat(result.budgetExhausted()).isTrue();
      assertThat(result.usedFullFallback()).isTrue();
      assertValidPlacement(result.placement(), scaledDesired);
      final var loads = PlacementInvariants.loadsOf(result.placement(), scaledDesired);
      assertThat(loads.get(MemberId.from(4))).isPositive();
    }
  }

  private record Broker(MemberId id, Set<PartitionId> partitions) {}
}
