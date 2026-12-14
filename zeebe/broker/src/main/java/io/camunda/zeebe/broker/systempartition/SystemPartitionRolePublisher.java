/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.partitioning.topology.TopologyManagerImpl;
import org.jspecify.annotations.NullMarked;

/**
 * Publishes the Raft role of this broker's replica of the system partition in the topology, as a
 * data partition does, so that every broker knows the leader. A member that cannot lead, and a
 * candidate, are published as followers: only a leader is published as the leader.
 */
@NullMarked
final class SystemPartitionRolePublisher {

  private final TopologyManagerImpl topology;

  SystemPartitionRolePublisher(final TopologyManagerImpl topology) {
    this.topology = topology;
  }

  void onNewRole(final Role role, final long term) {
    final int partitionId = SystemPartition.PARTITION_ID.number();
    if (role == Role.LEADER) {
      topology.setLeader(term, partitionId);
    } else if (role == Role.INACTIVE) {
      topology.setInactive(partitionId);
    } else {
      topology.setFollower(partitionId);
    }
  }
}
