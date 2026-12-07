/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import org.junit.jupiter.api.Test;

final class SystemPartitionRolePublisherTest {

  private final TopologyManagerImpl topology = mock(TopologyManagerImpl.class);
  private final SystemPartitionRolePublisher publisher = new SystemPartitionRolePublisher(topology);

  @Test
  void shouldPublishTheLeaderWithItsTerm() {
    // when
    publisher.onNewRole(Role.LEADER, 7L);

    // then
    verify(topology).setLeader(7L, SystemPartition.PARTITION_ID.number());
  }

  @Test
  void shouldPublishAFollowerAndAPassiveMemberAsFollowers() {
    // when
    publisher.onNewRole(Role.FOLLOWER, 1L);
    publisher.onNewRole(Role.PASSIVE, 1L);

    // then a member that cannot lead still has the partition, and is not the leader
    verify(topology, times(2)).setFollower(SystemPartition.PARTITION_ID.number());
  }

  @Test
  void shouldNotKeepPublishingLeadershipWhenACandidate() {
    // when
    publisher.onNewRole(Role.CANDIDATE, 2L);

    // then
    verify(topology).setFollower(SystemPartition.PARTITION_ID.number());
  }

  @Test
  void shouldPublishAnInactiveReplicaAsInactive() {
    // when
    publisher.onNewRole(Role.INACTIVE, 2L);

    // then
    verify(topology).setInactive(SystemPartition.PARTITION_ID.number());
  }
}
