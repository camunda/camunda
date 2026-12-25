/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.cluster.RaftMember.Type;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class SystemPartitionMembersTest {

  @Test
  void shouldMakeEveryBrokerAMember() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setClusterSize(3);
    // the data partitions are not replicated on every broker
    brokerCfg.getCluster().setReplicationFactor(1);

    // when
    final var metadata = metadata(brokerCfg);

    // then
    assertThat(metadata.id()).isEqualTo(SystemPartition.PARTITION_ID);
    assertThat(metadata.members())
        .containsExactlyInAnyOrder(MemberId.from(0), MemberId.from(1), MemberId.from(2));
  }

  @Test
  void shouldMakeEveryBrokerOfEveryZoneAMember() {
    // given
    final var brokerCfg = new BrokerCfg();
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    partitioning.setScheme(Scheme.ZONE_AWARE);
    partitioning.setZoneAware(
        new ZoneAwareCfg(
            List.of(
                new ZoneCfg("zone-b", 2, 1, 1),
                new ZoneCfg("zone-a", 2, 2, 2),
                // a zone without replicas of the data partitions
                new ZoneCfg("witness", 1, 0, 0))));

    // when
    final var metadata = metadata(brokerCfg);

    // then
    assertThat(metadata.members())
        .containsExactlyInAnyOrder(
            MemberId.from("zone-a", 0),
            MemberId.from("zone-a", 1),
            MemberId.from("zone-b", 0),
            MemberId.from("zone-b", 1),
            MemberId.from("witness", 0));
  }

  @Test
  void shouldGiveEveryMemberADifferentPriority() {
    // given
    final var brokerCfg = new BrokerCfg();
    brokerCfg.getCluster().setClusterSize(3);

    // when
    final var metadata = metadata(brokerCfg);

    // then
    assertThat(metadata.members())
        .extracting(metadata::getPriority)
        .containsExactlyInAnyOrder(1, 2, 3);
    assertThat(metadata.getTargetPriority()).isEqualTo(3);
    assertThat(metadata.getPrimary()).hasValue(MemberId.from(0));
  }

  @Test
  void shouldCalculateTheSameMembersWhateverTheOrderOfTheZones() {
    // given
    final var zoneA = new ZoneCfg("zone-a", 2, 1, 2);
    final var zoneB = new ZoneCfg("zone-b", 2, 1, 1);

    // when
    final var metadata = metadata(zoneAware(List.of(zoneA, zoneB)));
    final var reordered = metadata(zoneAware(List.of(zoneB, zoneA)));

    // then
    assertThat(reordered).isEqualTo(metadata);
  }

  @Test
  void shouldGiveTheVotersTheHighestPriorities() {
    // given
    final var memberTypes =
        Map.of(
            MemberId.from(0), Type.ACTIVE,
            MemberId.from(1), Type.PASSIVE,
            MemberId.from(2), Type.ACTIVE);

    // when
    final var metadata = SystemPartitionMembers.metadata(memberTypes);

    // then
    assertThat(metadata.getPriority(MemberId.from(0))).isEqualTo(3);
    assertThat(metadata.getPriority(MemberId.from(2))).isEqualTo(2);
    assertThat(metadata.getPriority(MemberId.from(1))).isEqualTo(1);
    assertThat(metadata.getPrimary()).hasValue(MemberId.from(0));
  }

  private static PartitionMetadata metadata(final BrokerCfg brokerCfg) {
    return SystemPartitionMembers.metadata(SystemPartitionMembers.memberTypes(brokerCfg));
  }

  private static BrokerCfg zoneAware(final List<ZoneCfg> zones) {
    final var brokerCfg = new BrokerCfg();
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    partitioning.setScheme(Scheme.ZONE_AWARE);
    partitioning.setZoneAware(new ZoneAwareCfg(zones));
    return brokerCfg;
  }
}
