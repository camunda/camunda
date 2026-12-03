/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember.Type;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMembers.VotingZone;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class SystemPartitionMemberTypesTest {

  @Test
  void shouldMakeTheBrokersWithTheLowestNodeIdsOfEachZoneVoters() {
    // given
    final var zones = List.of(new VotingZone("zone-a", 3, 2), new VotingZone("zone-b", 2, 1));

    // when
    final var types = SystemPartitionMembers.memberTypes(zones);

    // then
    assertThat(types)
        .isEqualTo(
            Map.of(
                MemberId.from("zone-a", 0), Type.ACTIVE,
                MemberId.from("zone-a", 1), Type.ACTIVE,
                MemberId.from("zone-a", 2), Type.PASSIVE,
                MemberId.from("zone-b", 0), Type.ACTIVE,
                MemberId.from("zone-b", 1), Type.PASSIVE));
  }

  @Test
  void shouldNameTheMembersOfAClusterWithoutZonesByNodeId() {
    // given
    final var zones = List.of(new VotingZone(null, 2, 1));

    // when
    final var types = SystemPartitionMembers.memberTypes(zones);

    // then
    assertThat(types)
        .isEqualTo(Map.of(MemberId.from(0), Type.ACTIVE, MemberId.from(1), Type.PASSIVE));
  }

  @Test
  void shouldCalculateTheSameTypesWhateverTheOrderOfTheZones() {
    // given
    final var zoneA = new VotingZone("zone-a", 3, 2);
    final var zoneB = new VotingZone("zone-b", 3, 1);

    // when
    final var types = SystemPartitionMembers.memberTypes(List.of(zoneA, zoneB));
    final var reordered = SystemPartitionMembers.memberTypes(List.of(zoneB, zoneA));

    // then
    assertThat(reordered).isEqualTo(types);
  }

  @Test
  void shouldRejectZonesWithoutVoters() {
    // given
    final var zones = List.of(new VotingZone("zone-a", 2, 0), new VotingZone("zone-b", 2, 0));

    // when - then
    assertThatThrownBy(() -> SystemPartitionMembers.memberTypes(zones))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at least one voter");
  }

  @Test
  void shouldRejectMoreVotersThanBrokersInAZone() {
    // when - then
    assertThatThrownBy(() -> new VotingZone("zone-a", 2, 3))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("zone-a");
  }
}
