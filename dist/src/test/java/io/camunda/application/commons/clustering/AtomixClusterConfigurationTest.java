/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.clustering;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.ClusterConfig;
import io.atomix.cluster.MemberConfig;
import io.atomix.cluster.MemberId;
import io.atomix.cluster.NodeConfig;
import io.atomix.cluster.discovery.BootstrapDiscoveryConfig;
import io.atomix.cluster.messaging.MessagingConfig;
import io.atomix.cluster.protocol.SwimMembershipProtocolConfig;
import io.atomix.utils.Version;
import io.atomix.utils.net.Address;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration.SchedulerIdentity;
import io.camunda.zeebe.cluster.gossip.swim.SwimClusterGossiper;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.gossip.GossipClusterMembers;
import io.camunda.zeebe.clusterbehavior.members.ClusterMember;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.test.util.socket.SocketUtil;
import io.camunda.zeebe.util.VersionUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Starts the cluster of {@link AtomixClusterConfiguration} next to another SWIM member, to check
 * what that member sees of it.
 */
final class AtomixClusterConfigurationTest {

  private static final MemberId OBSERVER_ID = MemberId.from("observer");
  private static final MemberId MEMBER_ID = MemberId.from("member");
  private static final Duration GOSSIP_INTERVAL = Duration.ofMillis(50);

  /**
   * SWIM only looks for changes to a member's own properties when it gossips, so a member that
   * doesn't gossip during the test can only show the others the values it had when it started.
   */
  private static final Duration NO_GOSSIP_DURING_TEST = Duration.ofHours(1);

  private final Address observerAddress = nextAddress();
  private final Address memberAddress = nextAddress();
  private final List<AutoCloseable> resources = new ArrayList<>();

  @AfterEach
  void tearDown() {
    CloseHelper.closeAll(resources.reversed());
  }

  @Test
  void shouldShowTheTypeAndSupportedSetWithTheFirstNewsOfTheMember() {
    // given
    final var seenByObserver = startObserver();
    final var configuration =
        new AtomixClusterConfiguration(
            clusterConfig(MEMBER_ID, memberAddress, NO_GOSSIP_DURING_TEST),
            new SchedulerIdentity("Gateway", MEMBER_ID.id()),
            new SimpleMeterRegistry(),
            MemberType.GATEWAY);

    // when
    final var clusterAndGossiper = configuration.clusterAndGossiper();
    resources.add(() -> clusterAndGossiper.cluster().stop().join());
    resources.add(clusterAndGossiper.gossiper());

    // then
    final var expected =
        new ClusterMember(
            MEMBER_ID, MemberType.GATEWAY, Optional.of(ClusterBehavior.supportedByThisBinary()));
    Awaitility.await().untilAsserted(() -> assertThat(seenWithMember(seenByObserver)).isNotEmpty());
    assertThat(seenWithMember(seenByObserver)).containsOnly(expected);
  }

  /**
   * Starts a member that records what it sees of the cluster members, each time they change.
   *
   * @return the snapshots it saw, one per change
   */
  private List<Map<MemberId, ClusterMember>> startObserver() {
    final var cluster =
        new AtomixCluster(
            clusterConfig(OBSERVER_ID, observerAddress, GOSSIP_INTERVAL),
            Version.from(VersionUtil.getVersion()),
            "observer",
            new SimpleMeterRegistry());
    resources.add(() -> cluster.stop().join());
    final var gossiper = new SwimClusterGossiper(cluster.getMembershipService());
    gossiper.start();
    resources.add(gossiper);
    final var members = new GossipClusterMembers(cluster.getMembershipService(), gossiper);
    resources.add(members);
    final var seen = new CopyOnWriteArrayList<Map<MemberId, ClusterMember>>();
    members.subscribe(Runnable::run, () -> seen.add(members.snapshot()));
    cluster.start().join();
    return seen;
  }

  private ClusterConfig clusterConfig(
      final MemberId id, final Address address, final Duration gossipInterval) {
    return new ClusterConfig()
        .setNodeConfig(new MemberConfig().setId(id).setAddress(address))
        .setDiscoveryConfig(
            new BootstrapDiscoveryConfig()
                .setNodes(
                    List.of(
                        new NodeConfig().setId(OBSERVER_ID.id()).setAddress(observerAddress),
                        new NodeConfig().setId(MEMBER_ID.id()).setAddress(memberAddress))))
        .setMessagingConfig(
            new MessagingConfig().setInterfaces(List.of(address.host())).setPort(address.port()))
        .setProtocolConfig(
            new SwimMembershipProtocolConfig()
                .setGossipInterval(gossipInterval)
                .setProbeInterval(Duration.ofMillis(100))
                .setSyncInterval(Duration.ofSeconds(1))
                .setFailureTimeout(Duration.ofSeconds(2)));
  }

  private static List<ClusterMember> seenWithMember(final List<Map<MemberId, ClusterMember>> seen) {
    return seen.stream()
        .filter(snapshot -> snapshot.containsKey(MEMBER_ID))
        .map(snapshot -> snapshot.get(MEMBER_ID))
        .toList();
  }

  private static Address nextAddress() {
    final var address = SocketUtil.getNextAddress();
    return Address.from(address.getHostString(), address.getPort());
  }
}
