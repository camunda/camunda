/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.cluster.RaftMember.Type;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Calculates the members of the system partition from the static configuration, so that every
 * broker bootstraps with the same members without asking another broker.
 *
 * <p>For now every broker of the cluster is a voter. Which brokers vote and which are passive
 * members is decided once Raft can bootstrap with member types.
 */
@NullMarked
final class SystemPartitionMembers {

  private SystemPartitionMembers() {}

  static PartitionMetadata metadata(final BrokerCfg brokerCfg) {
    final var members = members(brokerCfg);
    // Priority election derives the election timeout of a voter from its priority, so voters with
    // the same priority time out together and split the vote. Which voter is preferred as leader
    // does not matter here, the priorities only have to differ.
    final Map<MemberId, Integer> priorities = new HashMap<>();
    for (int i = 0; i < members.size(); i++) {
      priorities.put(members.get(i), members.size() - i);
    }
    return new PartitionMetadata(
        SystemPartition.PARTITION_ID,
        Set.copyOf(members),
        Map.copyOf(priorities),
        members.size(),
        members.getFirst());
  }

  /** Every broker of the static configuration, in the same order on every broker. */
  static List<MemberId> members(final BrokerCfg brokerCfg) {
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    final Stream<MemberId> members;
    if (partitioning.getScheme() == Scheme.ZONE_AWARE) {
      members =
          partitioning.getZoneAware().zones().stream()
              .flatMap(
                  zone ->
                      IntStream.range(0, zone.numberOfBrokers())
                          .mapToObj(nodeId -> MemberId.from(zone.name(), nodeId)));
    } else {
      members =
          IntStream.range(0, brokerCfg.getCluster().getClusterSize()).mapToObj(MemberId::from);
    }
    return members.sorted(MemberId.ID_COMPARATOR).toList();
  }

  /**
   * The type of every member of the system partition for its first start, with the default number
   * of voters of the static configuration.
   */
  static Map<MemberId, Type> memberTypes(final BrokerCfg brokerCfg) {
    return memberTypes(votingZones(brokerCfg));
  }

  /**
   * The zones with their default number of voters. In a zone, the voters are its replicas of the
   * data partitions, or a single voter in a zone without replicas, such as the control zone of a
   * cluster over two and a half regions. Without zones, they are the largest odd number that is not
   * above the replication factor and the cluster size: an even number of voters tolerates no more
   * failures than the odd number below it.
   */
  static List<VotingZone> votingZones(final BrokerCfg brokerCfg) {
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    if (partitioning.getScheme() == Scheme.ZONE_AWARE) {
      return partitioning.getZoneAware().zones().stream()
          .map(
              zone ->
                  new VotingZone(
                      zone.name(), zone.numberOfBrokers(), Math.max(1, zone.numberOfReplicas())))
          .toList();
    }
    final var cluster = brokerCfg.getCluster();
    final var maxVoters = Math.min(cluster.getReplicationFactor(), cluster.getClusterSize());
    final var voters = maxVoters % 2 == 0 ? maxVoters - 1 : maxVoters;
    return List.of(new VotingZone(null, cluster.getClusterSize(), voters));
  }

  /**
   * The type of every member of the system partition for its first start: in each zone, the brokers
   * with the lowest node ids are voters ({@link Type#ACTIVE}) and the others are {@link
   * Type#PASSIVE}. The result depends only on the zones, so that every broker calculates the same
   * members: two brokers that disagree could elect two leaders in one term.
   */
  static Map<MemberId, Type> memberTypes(final Collection<VotingZone> zones) {
    if (zones.stream().mapToInt(VotingZone::voters).sum() < 1) {
      throw new IllegalArgumentException(
          "Expected the system partition to have at least one voter, but it has none in %s"
              .formatted(zones));
    }
    final var types = new HashMap<MemberId, Type>();
    for (final var zone : zones) {
      for (int nodeId = 0; nodeId < zone.brokers(); nodeId++) {
        types.put(
            MemberId.from(zone.name(), nodeId),
            nodeId < zone.voters() ? Type.ACTIVE : Type.PASSIVE);
      }
    }
    return Map.copyOf(types);
  }

  /**
   * The brokers of a zone, or all brokers of a cluster without zones, and how many of them are
   * voters of the system partition.
   */
  record VotingZone(@Nullable String name, int brokers, int voters) {
    VotingZone {
      if (voters < 0 || voters > brokers) {
        throw new IllegalArgumentException(
            "Expected between 0 and %d voters of the system partition in zone '%s', but got %d"
                .formatted(brokers, name, voters));
      }
    }
  }
}
