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
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneRole;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMembers.VotingZone;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

  @ParameterizedTest(name = "cluster size {0}, replication factor {1}: {2} voters")
  @CsvSource({"5, 3, 3", "5, 5, 5", "4, 4, 3", "3, 2, 1", "6, 1, 1", "2, 3, 1"})
  void shouldMakeAnOddNumberOfBrokersVotersInASingleRegion(
      final int clusterSize, final int replicationFactor, final int voters) {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setClusterSize(clusterSize);
    brokerCfg.getCluster().setReplicationFactor(replicationFactor);

    // when
    final var types = SystemPartitionMembers.memberTypes(brokerCfg);

    // then
    assertThat(types).hasSize(clusterSize);
    IntStream.range(0, clusterSize)
        .forEach(
            nodeId ->
                assertThat(types)
                    .containsEntry(
                        MemberId.from(nodeId), nodeId < voters ? Type.ACTIVE : Type.PASSIVE));
  }

  @Test
  void shouldMakeTheReplicasOfEachRegionVotersInADualRegionCluster() {
    // given
    final var brokerCfg =
        zoneAware(List.of(new ZoneCfg("region-a", 4, 2, 2), new ZoneCfg("region-b", 4, 2, 1)));

    // when
    final var types = SystemPartitionMembers.memberTypes(brokerCfg);

    // then
    assertThat(voters(types))
        .containsExactlyInAnyOrder(
            MemberId.from("region-a", 0),
            MemberId.from("region-a", 1),
            MemberId.from("region-b", 0),
            MemberId.from("region-b", 1));
    assertThat(types).hasSize(8);
  }

  @Test
  void shouldMakeOneBrokerOfTheControlZoneAVoterInTwoAndAHalfRegions() {
    // given
    final var brokerCfg =
        zoneAware(
            List.of(
                new ZoneCfg("region-a", 3, 2, 2),
                new ZoneCfg("region-b", 3, 2, 1),
                // the control zone has no replicas of the data partitions
                new ZoneCfg("control", 2, 0, 0, ZoneRole.CONTROL)));

    // when
    final var types = SystemPartitionMembers.memberTypes(brokerCfg);

    // then
    assertThat(voters(types))
        .containsExactlyInAnyOrder(
            MemberId.from("region-a", 0),
            MemberId.from("region-a", 1),
            MemberId.from("region-b", 0),
            MemberId.from("region-b", 1),
            MemberId.from("control", 0));
    assertThat(types).hasSize(8);
  }

  @Test
  void shouldCalculateTheSameTypesOnEveryBroker() {
    // given
    final var zones = List.of(new ZoneCfg("region-a", 3, 2, 2), new ZoneCfg("region-b", 3, 1, 1));
    final var expected = SystemPartitionMembers.memberTypes(zoneAware(zones));

    // when - then
    for (final var zone : zones) {
      for (int nodeId = 0; nodeId < zone.numberOfBrokers(); nodeId++) {
        final var brokerCfg = zoneAware(zones);
        brokerCfg.getCluster().setZone(zone.name());
        brokerCfg.getCluster().setNodeId(nodeId);
        assertThat(SystemPartitionMembers.memberTypes(brokerCfg)).isEqualTo(expected);
      }
    }
  }

  private static List<MemberId> voters(final Map<MemberId, Type> types) {
    return types.entrySet().stream()
        .filter(entry -> entry.getValue() == Type.ACTIVE)
        .map(Map.Entry::getKey)
        .toList();
  }

  private static BrokerCfg zoneAware(final List<ZoneCfg> zones) {
    final var brokerCfg = new BrokerCfg();
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    partitioning.setScheme(Scheme.ZONE_AWARE);
    partitioning.setZoneAware(new ZoneAwareCfg(zones));
    return brokerCfg;
  }
}
