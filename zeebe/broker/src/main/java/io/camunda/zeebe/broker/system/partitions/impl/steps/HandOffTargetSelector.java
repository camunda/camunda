/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;

/**
 * Chooses the replica that a leader which cannot process a record from a newer broker version hands
 * leadership to: one that runs at least the version that wrote the record.
 */
final class HandOffTargetSelector {

  private static final Comparator<VersionInfo> VERSION_ORDER =
      Comparator.comparingInt(VersionInfo::getMajorVersion)
          .thenComparingInt(VersionInfo::getMinorVersion)
          .thenComparingInt(VersionInfo::getPatchVersion);

  private HandOffTargetSelector() {}

  /**
   * Picks among the other replicas of the partition the reachable one with the lowest member id
   * whose gossiped broker version is at least {@code requiredVersion}. Raft does not expose how far
   * a replica has caught up, so all such replicas are treated alike.
   *
   * @param replicas all members of the partition, including the local one
   * @param partitionGroup the partition group, which selects the broker info among the member's
   *     properties
   * @return the member to hand over to, empty if no replica is known to run a suitable version
   */
  static Optional<MemberId> select(
      final Collection<MemberId> replicas,
      final ClusterMembershipService membershipService,
      final String partitionGroup,
      final VersionInfo requiredVersion) {
    final var localMemberId = membershipService.getLocalMember().id();
    return replicas.stream()
        .filter(replica -> !replica.equals(localMemberId))
        .sorted()
        .filter(
            replica ->
                runsAtLeast(membershipService.getMember(replica), partitionGroup, requiredVersion))
        .findFirst();
  }

  private static boolean runsAtLeast(
      final Member member, final String partitionGroup, final VersionInfo requiredVersion) {
    if (member == null || !member.isReachable()) {
      return false;
    }
    final var brokerInfo = BrokerInfo.fromProperties(member.properties(), partitionGroup);
    if (brokerInfo == null) {
      return false;
    }
    return VERSION_ORDER.compare(VersionInfo.parse(brokerInfo.getVersion()), requiredVersion) >= 0;
  }
}
