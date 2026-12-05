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
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;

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
}
