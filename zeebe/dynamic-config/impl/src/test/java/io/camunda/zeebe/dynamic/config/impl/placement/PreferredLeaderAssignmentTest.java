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
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.dynamic.config.state.PartitionDistributorConfig.ZoneSpec;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
            hosts, 18, 2, Map.of("heavy", 8L, "light", 1L), layout.assignments().keySet());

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
            Set.of(a, b, c), 9, 2, Map.of("heavy", 8L, "light", 1L), layout.assignments().keySet());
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
    final var id = new PartitionId("tenant", 1);
    final var hosts = Set.of(a, b, c);
    final var layout = new ZonePlacement(Map.of(id, hosts));
    final var desired = new DesiredZone(hosts, 1, 3, Map.of("tenant", 1L), Set.of(id));
    final var zones = List.of(new ZoneSpec("west", 1, 10), new ZoneSpec("east", 2, 100));
    final var previous = new PartitionMetadata(id, hosts, Map.of(c, 3, a, 2, b, 1), 3, c);

    // when
    final var result =
        PreferredLeaderAssignment.assign(layout, desired, zones, Map.of(id, previous)).get(id);

    // then
    assertThat(result.getPrimary()).contains(a);
    assertThat(result.getPriority(a)).isEqualTo(3);
    assertThat(result.getPriority(b)).isEqualTo(2);
    assertThat(result.getPriority(c)).isEqualTo(1);
  }
}
