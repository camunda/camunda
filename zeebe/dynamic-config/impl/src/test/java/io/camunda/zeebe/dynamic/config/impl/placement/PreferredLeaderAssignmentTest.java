/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.DUAL_REGION;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.ZONE_A_0;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.ZONE_A_1;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.ZONE_B_0;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.ZONE_B_1;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.dynamic.config.state.PartitionDistributorConfig.ZoneSpec;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

final class PreferredLeaderAssignmentTest {
  @Test
  void shouldSpreadHeavyLeadersWithoutMovingReplicas() {
    // given
    final var a = MemberId.from(0);
    final var b = MemberId.from(1);
    final var hosts = Set.of(a, b);
    final var heavy1 = new PartitionId("heavy", 1);
    final var heavy2 = new PartitionId("heavy", 2);
    final var light1 = new PartitionId("light", 1);
    final var light2 = new PartitionId("light", 2);
    final var layout =
        new ZonePlacement(Map.of(heavy1, hosts, heavy2, hosts, light1, hosts, light2, hosts));
    final var desired =
        new DesiredZone(
            hosts, 18, 2, Map.of("heavy", 8.0, "light", 1.0), layout.assignments().keySet());

    // when
    final var result = PreferredLeaderAssignment.assign(layout, desired, List.of(), Map.of());

    // then
    assertThat(result.get(heavy1).getPrimary()).isNotEqualTo(result.get(heavy2).getPrimary());
    assertThat(result.get(light1).getPrimary()).isNotEqualTo(result.get(light2).getPrimary());
    assertThat(result.values())
        .allSatisfy(
            metadata -> {
              assertThat(metadata.members()).containsExactlyInAnyOrder(a, b);
              assertThat(metadata.getPriority(metadata.getPrimary().orElseThrow())).isEqualTo(2);
            });
    assertThat(PreferredLeaderAssignment.assign(layout, desired, List.of(), result))
        .isEqualTo(result);
  }

  @Test
  void shouldPreferLessLoadedFollowerEvenWhenItIsNotThePreviousPrimary() {
    // given
    final var a = MemberId.from(0);
    final var b = MemberId.from(1);
    final var c = MemberId.from(2);
    final var heavy = new PartitionId("heavy", 1);
    final var light = new PartitionId("light", 1);
    final var layout = new ZonePlacement(Map.of(heavy, Set.of(a, c), light, Set.of(a, b)));
    final var desired =
        new DesiredZone(
            Set.of(a, b, c),
            9,
            2,
            Map.of("heavy", 8.0, "light", 1.0),
            layout.assignments().keySet());
    final var previous = new PartitionMetadata(light, Set.of(a, b), Map.of(a, 2, b, 1), 2, a);

    // when
    final var result =
        PreferredLeaderAssignment.assign(layout, desired, List.of(), Map.of(light, previous));

    // then
    assertThat(result.get(light).getPrimary()).contains(b);
    assertThat(result.get(light).getPriority(a)).isEqualTo(1);
  }

  @Test
  void shouldKeepLeadershipAndFailoverInThePreferredZone() {
    // given
    final var a = MemberId.from("east", 0);
    final var b = MemberId.from("east", 1);
    final var c = MemberId.from("west", 0);
    final var d = MemberId.from("west", 1);
    final var id = new PartitionId("tenant", 1);
    final var other = new PartitionId("tenant", 2);
    final var hosts = Set.of(a, b, c);
    // Both preferred hosts are busier than either west replica, even before leadership.
    final var layout = new ZonePlacement(Map.of(id, hosts, other, Set.of(a, b, d)));
    final var desired =
        new DesiredZone(Set.of(a, b, c, d), 2, 3, Map.of("tenant", 1.0), Set.of(id, other));
    final var zones = List.of(new ZoneSpec("west", 1, 10), new ZoneSpec("east", 2, 100));
    final var previous = new PartitionMetadata(id, hosts, Map.of(c, 3, a, 2, b, 1), 3, c);

    // when
    final var result =
        PreferredLeaderAssignment.assign(layout, desired, zones, Map.of(id, previous));

    // then
    assertThat(result.get(id).getPrimary()).contains(a);
    assertThat(result.get(id).getPriority(a)).isEqualTo(3);
    assertThat(result.get(id).getPriority(b)).isEqualTo(2);
    assertThat(result.get(id).getPriority(c)).isEqualTo(1);
    assertThat(result.get(other).getPrimary()).contains(b);
  }

  @Test
  void shouldRetainPreviousLeaderInTiedZoneWhenTransferWouldOnlySwapScores() {
    // given
    final var hosts = Set.of(ZONE_A_0, ZONE_A_1, ZONE_B_0, ZONE_B_1);
    final var id = new PartitionId("tenant", 1);
    final var layout = new ZonePlacement(Map.of(id, hosts));
    final var desired = new DesiredZone(hosts, 0.01, 4, Map.of("tenant", 0.01), Set.of(id));
    final var previous =
        new PartitionMetadata(
            id, hosts, Map.of(ZONE_B_1, 4, ZONE_B_0, 3, ZONE_A_1, 2, ZONE_A_0, 1), 4, ZONE_B_1);

    // when
    final var result =
        PreferredLeaderAssignment.assign(layout, desired, DUAL_REGION, Map.of(id, previous));

    // then
    assertThat(result.get(id).getPrimary()).contains(ZONE_B_1);
  }

  @Property(tries = 100)
  void shouldChangeEligibleLeadersOnlyForStrictlyBetterBalance(
      @ForAll @Size(min = 1, max = 60)
          final List<@DoubleRange(min = 0.01, max = 100) Double> shares) {
    // given
    final var brokers = List.of(MemberId.from(0), MemberId.from(1), MemberId.from(2));
    final var tenantShares = new HashMap<String, Double>();
    final var assignments = new HashMap<PartitionId, Set<MemberId>>();
    final var previous = new HashMap<PartitionId, PartitionMetadata>();
    for (int i = 0; i < shares.size(); i++) {
      final var id = new PartitionId("tenant" + i, 1);
      final var follower = brokers.get(i % brokers.size());
      final var primary = brokers.get((i + 1) % brokers.size());
      final var hosts = Set.of(primary, follower);
      tenantShares.put(id.group(), shares.get(i));
      assignments.put(id, hosts);
      previous.put(
          id, new PartitionMetadata(id, hosts, Map.of(primary, 2, follower, 1), 2, primary));
    }
    final var layout = new ZonePlacement(assignments);
    final var desired =
        new DesiredZone(
            Set.copyOf(brokers),
            shares.stream().mapToDouble(Double::doubleValue).sum(),
            2,
            tenantShares,
            assignments.keySet());

    // when
    final var result = PreferredLeaderAssignment.assign(layout, desired, List.of(), previous);

    // then
    assertThat(result).containsOnlyKeys(assignments.keySet());
    result.forEach(
        (id, metadata) -> {
          assertThat(metadata.members()).containsExactlyInAnyOrderElementsOf(assignments.get(id));
          assertThat(metadata.getPrimary())
              .hasValueSatisfying(
                  primary -> assertThat(metadata.getPriority(primary)).isEqualTo(2));
        });
    if (!result.equals(previous)) {
      assertThat(sumOfSquaredScores(result, desired))
          .isLessThan(sumOfSquaredScores(previous, desired));
    }
  }

  @Property
  void shouldSpreadLeadersAcrossTiedZonesAndFailOverLocally(
      @ForAll @IntRange(min = 1, max = 48) final int partitions) {
    // given
    final var hosts = Set.of(ZONE_A_0, ZONE_A_1, ZONE_B_0, ZONE_B_1);
    final var assignments = new HashMap<PartitionId, Set<MemberId>>();
    for (int i = 1; i <= partitions; i++) {
      assignments.put(new PartitionId("tenant", i), hosts);
    }
    final var desired =
        new DesiredZone(hosts, partitions, 4, Map.of("tenant", 1.0), assignments.keySet());

    // when
    final var result =
        PreferredLeaderAssignment.assign(
            new ZonePlacement(assignments), desired, DUAL_REGION, Map.of());

    // then
    final var leaderCounts = new HashMap<MemberId, Integer>();
    for (final var metadata : result.values()) {
      final var primary = metadata.getPrimary().orElseThrow();
      leaderCounts.merge(primary, 1, Integer::sum);
      assertThat(metadata.getPriority(primary)).isEqualTo(4);
      assertThat(metadata.members())
          .extracting(metadata::getPriority)
          .containsExactlyInAnyOrder(1, 2, 3, 4);
      for (final var host : hosts) {
        assertThat(metadata.getPriority(host) >= 3).isEqualTo(host.isInZone(primary.zone()));
      }
    }
    for (final var host : hosts) {
      assertThat(leaderCounts.getOrDefault(host, 0))
          .isBetween(partitions / 4, Math.ceilDiv(partitions, 4));
    }
  }

  private static double sumOfSquaredScores(
      final Map<PartitionId, PartitionMetadata> plan, final DesiredZone desired) {
    final var scores = new HashMap<MemberId, Double>();
    plan.forEach(
        (id, metadata) -> {
          final var primary = metadata.getPrimary().orElseThrow();
          for (final var host : metadata.members()) {
            scores.merge(
                host, desired.shareOf(id) * (host.equals(primary) ? 1.3 : 1.0), Double::sum);
          }
        });
    return scores.values().stream().mapToDouble(score -> score * score).sum();
  }
}
