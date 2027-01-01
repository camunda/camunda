/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.test;

import io.atomix.cluster.AtomixCluster;
import io.atomix.utils.Version;
import io.camunda.zeebe.broker.clustering.ClusterConfigFactory;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.swim.SwimClusterGossiper;
import io.camunda.zeebe.clusterbehavior.gossip.MemberGossip;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.util.VersionUtil;
import io.micrometer.core.instrument.MeterRegistry;

public final class TestClusterFactory {
  private TestClusterFactory() {}

  public static AtomixCluster createAtomixCluster(
      final BrokerCfg config, final MeterRegistry meterRegistry) {
    final var clusterConfig = new ClusterConfigFactory().mapConfiguration(config);
    return new AtomixCluster(
        clusterConfig, Version.from(VersionUtil.getVersion()), "", meterRegistry);
  }

  /**
   * Creates and starts the gossiper of a broker on the given cluster, as the application does. Call
   * it before the cluster starts, so that the other members see the broker's type from the start.
   * The caller owns the gossiper and must close it when the broker stops.
   */
  public static ClusterGossiper createClusterGossiper(final AtomixCluster cluster) {
    final var gossiper = new SwimClusterGossiper(cluster.getMembershipService());
    gossiper.start();
    MemberGossip.publish(gossiper, MemberType.BROKER);
    return gossiper;
  }
}
