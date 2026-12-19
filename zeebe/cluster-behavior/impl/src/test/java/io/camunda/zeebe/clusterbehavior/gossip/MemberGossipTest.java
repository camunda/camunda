/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import static io.camunda.zeebe.clusterbehavior.gossip.ClusterBehaviorGossipKeys.MEMBER_TYPE;
import static io.camunda.zeebe.clusterbehavior.gossip.ClusterBehaviorGossipKeys.SUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.testkit.InMemoryGossipCluster;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.util.SemanticVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;

final class MemberGossipTest {

  private static final MemberId MEMBER = MemberId.from(0);
  private static final MemberId PEER = MemberId.from(1);

  private final InMemoryGossipCluster cluster = new InMemoryGossipCluster();
  private final ClusterGossiper member = cluster.addMember(MEMBER);
  private final ClusterGossiper peer = cluster.addMember(PEER);

  @ParameterizedTest
  @EnumSource(value = MemberType.class, mode = Mode.EXCLUDE, names = "UNKNOWN")
  void shouldPublishTheTypeOfTheMember(final MemberType type) {
    // when
    MemberGossip.publish(member, type);
    cluster.sync();

    // then
    assertThat(peer.get(MEMBER_TYPE, MEMBER)).contains(type);
  }

  @Test
  void shouldPublishTheSetThatThisBinarySupports() {
    // when
    MemberGossip.publish(member, MemberType.BROKER);
    cluster.sync();

    // then
    assertThat(peer.get(SUPPORTED, MEMBER)).contains(ClusterBehavior.supportedByThisBinary());
  }

  @Test
  void shouldPublishTheGivenSupportedSet() {
    // given
    final var supported =
        ClusterBehavior.ofOrdinals(new SemanticVersion(8, 12, 0, null, null), 0, 1, 2);

    // when
    MemberGossip.publish(member, MemberType.GATEWAY, supported);
    cluster.sync();

    // then
    assertThat(peer.get(MEMBER_TYPE, MEMBER)).contains(MemberType.GATEWAY);
    assertThat(peer.get(SUPPORTED, MEMBER)).contains(supported);
  }

  @Test
  void shouldKeepTheValuesWhenPublishedAgain() {
    // given
    MemberGossip.publish(member, MemberType.BROKER);

    // when
    MemberGossip.publish(member, MemberType.BROKER);
    cluster.sync();

    // then
    assertThat(peer.get(MEMBER_TYPE, MEMBER)).contains(MemberType.BROKER);
    assertThat(peer.get(SUPPORTED, MEMBER)).contains(ClusterBehavior.supportedByThisBinary());
  }

  @Test
  void shouldPublishNothingForTheUnknownType() {
    // when
    assertThatThrownBy(() -> MemberGossip.publish(member, MemberType.UNKNOWN))
        .isInstanceOf(IllegalArgumentException.class);
    cluster.sync();

    // then
    assertThat(peer.get(MEMBER_TYPE, MEMBER)).isEmpty();
    assertThat(peer.get(SUPPORTED, MEMBER)).isEmpty();
  }
}
