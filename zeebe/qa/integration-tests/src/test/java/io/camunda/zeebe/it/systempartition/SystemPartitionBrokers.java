/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;

/** The system partition and the meta store of a broker that a test started. */
final class SystemPartitionBrokers {

  private SystemPartitionBrokers() {}

  static SystemPartitionMetaStore metaStore(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getMetaStore();
  }

  static Role systemPartitionRole(final TestStandaloneBroker broker) {
    return broker
        .bean(Broker.class)
        .getBrokerContext()
        .getSystemPartition()
        .raftPartition()
        .getRole();
  }

  /**
   * Waits until the broker knows the given member as the leader of the system partition. A write
   * fails once the request timeout of the broker has passed, waiting for a leader included, and the
   * broker learns of a new leader some time after it was elected.
   */
  static void awaitKnowsLeader(final TestStandaloneBroker broker, final MemberId leader) {
    Awaitility.await("broker %s knows %s as the leader".formatted(broker.nodeId(), leader))
        .atMost(Duration.ofSeconds(60))
        .until(
            () -> {
              final var known =
                  broker
                      .bean(BrokerClient.class)
                      .getTopologyManager()
                      .getTopology(PartitionId.SYSTEM_PARTITION_GROUP)
                      .getLeaderForPartition(SystemPartition.PARTITION_ID.number());
              return known != null && known.memberId().equals(leader);
            });
  }

  /**
   * Creates the namespace through the broker and waits until its replica has it.
   *
   * <p>A write fails once the request timeout of the broker has passed, waiting for a leader
   * included, so the broker knows the leader of the system partition before it writes: a healthy
   * topology does not mean that the system partition has one yet.
   */
  static void createNamespace(final TestStandaloneBroker broker, final Namespace namespace) {
    Awaitility.await(
            "broker %s knows the leader of the system partition".formatted(broker.nodeId()))
        .atMost(Duration.ofSeconds(60))
        .until(
            () ->
                broker
                        .bean(BrokerClient.class)
                        .getTopologyManager()
                        .getTopology(PartitionId.SYSTEM_PARTITION_GROUP)
                        .getLeaderForPartition(SystemPartition.PARTITION_ID.number())
                    != null);
    final var namespaces = metaStore(broker).namespaces();
    namespaces.createNamespace(namespace).join(60, TimeUnit.SECONDS);
    // the replica of this broker applies the write shortly after it commits
    Awaitility.await("the replica of broker %s has the namespace".formatted(broker.nodeId()))
        .atMost(Duration.ofSeconds(60))
        .until(() -> namespaces.exists(namespace).join(5, TimeUnit.SECONDS));
  }
}
