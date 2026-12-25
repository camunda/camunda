/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.clustering;

import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.ClusterConfig;
import io.atomix.utils.Version;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration.SchedulerIdentity;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.swim.SwimClusterGossiper;
import io.camunda.zeebe.clusterbehavior.gossip.MemberGossip;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.util.VersionUtil;
import io.micrometer.core.instrument.MeterRegistry;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@NullMarked
public final class AtomixClusterConfiguration {

  private final ClusterConfig config;
  private final String actorSchedulerName;
  private final MeterRegistry meterRegistry;
  private final MemberType memberType;

  @Autowired
  public AtomixClusterConfiguration(
      final ClusterConfig config,
      final SchedulerIdentity schedulerIdentity,
      final MeterRegistry meterRegistry,
      final MemberType memberType) {

    this.config = config;
    actorSchedulerName = schedulerIdentity.name();
    this.meterRegistry = meterRegistry;
    this.memberType = memberType;
  }

  /**
   * Creates the cluster and the one gossiper that the whole process shares, publishes the type of
   * this member and the set that its binary supports, then starts the cluster. Both are created in
   * one place so that the gossiper is ready before the cluster joins the other members. The {@link
   * AtomixCluster} and {@link ClusterGossiper} beans hand out the two parts; use those beans rather
   * than this one.
   */
  @Bean
  public ClusterAndGossiper clusterAndGossiper() {
    final var atomixCluster =
        new AtomixCluster(
            config, Version.from(VersionUtil.getVersion()), actorSchedulerName, meterRegistry);
    final var gossiper = new SwimClusterGossiper(atomixCluster.getMembershipService());
    gossiper.start();
    // Must come before the start: the other members then get the values with the first news of
    // this member, and never see it without them. The broker and the gateway start the cluster
    // again later, which only returns this start.
    MemberGossip.publish(gossiper, memberType);
    atomixCluster.start();
    return new ClusterAndGossiper(atomixCluster, gossiper);
  }

  @Bean(destroyMethod = "stop")
  public AtomixCluster atomixCluster(final ClusterAndGossiper clusterAndGossiper) {
    return clusterAndGossiper.cluster();
  }

  @Bean(destroyMethod = "close")
  public ClusterGossiper clusterGossiper(final ClusterAndGossiper clusterAndGossiper) {
    return clusterAndGossiper.gossiper();
  }

  /** The cluster and its gossiper, created together by {@link #clusterAndGossiper()}. */
  public record ClusterAndGossiper(AtomixCluster cluster, ClusterGossiper gossiper) {}
}
