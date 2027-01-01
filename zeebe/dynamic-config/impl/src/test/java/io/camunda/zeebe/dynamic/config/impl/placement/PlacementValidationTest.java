/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static io.camunda.zeebe.dynamic.config.util.PhysicalTenantFixtures.partitionsOf;
import static io.camunda.zeebe.dynamic.config.util.ZoneFixtures.bareNodes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class PlacementValidationTest {

  @ParameterizedTest
  @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY})
  void shouldRejectNonFiniteBrokerCapacity(final double capacity) {
    // given
    final var brokers = bareNodes(3);
    final var shares = Map.of("t1", 1.0);
    final var partitions = partitionsOf("t1", 1);

    // when / then
    assertThatThrownBy(() -> new DesiredZone(brokers, capacity, 1, shares, partitions))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("brokerCapacity");
  }

  @ParameterizedTest
  @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY})
  void shouldRejectNonFiniteTenantShare(final double share) {
    // given
    final var brokers = bareNodes(3);
    final var partitions = partitionsOf("t1", 1);

    // when / then
    assertThatThrownBy(() -> new DesiredZone(brokers, 10.0, 1, Map.of("t1", share), partitions))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("share");
  }

  @Test
  void shouldRejectMissingCurrentShareForPlacedPartition() {
    // given
    final var broker = MemberId.from(0);
    final var placement = new ZonePlacement(Map.of(new PartitionId("t1", 1), Set.of(broker)));

    // when / then
    assertThatThrownBy(() -> new ZoneState(Set.of(broker), Map.of(), placement))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Missing current share for tenant 't1'");
  }

  @Test
  void shouldRejectDuplicatePartitionMetadata() {
    // given
    final var partitionId = new PartitionId("t1", 1);
    final var first =
        new PartitionMetadata(partitionId, Set.of(MemberId.from(0)), Map.of(), 0, null);
    final var second =
        new PartitionMetadata(partitionId, Set.of(MemberId.from(1)), Map.of(), 0, null);

    // when / then
    assertThatThrownBy(() -> new ZonePlacement(List.of(first, second)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Duplicate partition metadata");
  }

  @Test
  void shouldRejectInvalidInputs() {
    final var brokers = bareNodes(3);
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
                    new ZonePlacement(Map.of(new PartitionId("t1", 1), Set.of(MemberId.from(99))))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new IncrementalPlacementStrategy(-1L))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldMeasureBalanceInPercentagePoints() {
    // given — at capacity 8, the brokers are 25% and 75% utilized.
    final var loads = Map.of(MemberId.from(0), 2.0, MemberId.from(1), 6.0);

    // when
    final var peak = PlacementSupport.peakUtilizationPct(loads, 8.0);
    final var variance = PlacementSupport.utilizationVariancePctSq(loads, 8.0);
    final var deviation = PlacementSupport.utilizationStdDevPct(loads, 8.0);

    // then
    assertThat(peak).isEqualTo(75.0);
    assertThat(variance).isEqualTo(625.0);
    assertThat(deviation).isEqualTo(25.0);
  }

  @Test
  void shouldReturnEmptyPlanForEmptyDesiredZone() {
    // given
    final var desired = new DesiredZone(bareNodes(3), 10.0, 2, Map.of(), Set.of());

    // when
    final var result = new IncrementalPlacementStrategy().planWithStats(ZoneState.empty(), desired);

    // then
    assertThat(result.placement()).isEqualTo(ZonePlacement.empty());
    assertThat(result.usedFullFallback()).isFalse();
  }

  @Test
  void shouldTrimExcessReplicasToReplicationFactor() {
    // given
    final var brokers = bareNodes(3);
    final var shares = Map.of("t1", 1.0);
    final var partition = new PartitionId("t1", 1);
    final var current =
        new ZoneState(
            brokers,
            shares,
            new ZonePlacement(
                Map.of(partition, Set.of(MemberId.from(0), MemberId.from(1), MemberId.from(2)))));
    final var desired = new DesiredZone(brokers, 2.0, 2, shares, Set.of(partition));

    // when
    final var target = new IncrementalPlacementStrategy().plan(current, desired);

    // then
    PlacementInvariants.assertValidPlacement(target, desired);
    assertThat(target.hostsOf(partition))
        .hasSize(2)
        .isSubsetOf(current.placement().hostsOf(partition));
  }

  @Test
  void shouldRepairOverloadWhenCapacityDropsWithoutShareChange() {
    // given
    final var brokers = bareNodes(2);
    final var shares = Map.of("t1", 4.0);
    final var first = new PartitionId("t1", 1);
    final var second = new PartitionId("t1", 2);
    final var current =
        new ZoneState(
            brokers,
            shares,
            new ZonePlacement(
                Map.of(
                    first, Set.of(MemberId.from(0)),
                    second, Set.of(MemberId.from(0)))));
    final var desired = new DesiredZone(brokers, 5.0, 1, shares, Set.of(first, second));

    // when
    final var target = new IncrementalPlacementStrategy().plan(current, desired);

    // then
    PlacementInvariants.assertValidPlacement(target, desired);
    final var loads = PlacementInvariants.loadsOf(target, desired);
    assertThat(loads.get(MemberId.from(0))).isEqualTo(4.0);
    assertThat(loads.get(MemberId.from(1))).isEqualTo(4.0);
  }
}
