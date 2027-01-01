/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.members.MemberType;

/**
 * Publishes what a member is: its {@link MemberType} under {@link
 * ClusterBehaviorGossipKeys#MEMBER_TYPE}, and the set that its binary supports under {@link
 * ClusterBehaviorGossipKeys#SUPPORTED}. The coordinator reads both from every member, to decide
 * when it can enable a new set.
 */
public final class MemberGossip {

  private MemberGossip() {}

  /**
   * Publishes the type of this member and the set that this binary supports, from {@link
   * ClusterBehavior#supportedByThisBinary()}.
   *
   * <p>Call it after the cluster's membership service is created and before the cluster starts,
   * that is after {@code new AtomixCluster(...)} and before {@code AtomixCluster.start()}. Starting
   * the cluster hands the local member to SWIM, which copies the member's properties into the state
   * it announces before it sends anything. The values published before that are in the member's
   * first announcement, so no other member ever sees it without them. Published later, other
   * members see the member as {@link MemberType#UNKNOWN} for a while, and an unknown member stops
   * the coordinator from enabling a new set. So the order is: create the {@code AtomixCluster},
   * create the gossiper on its membership service, call this, and only then start the cluster.
   *
   * <p>Calling it again with the same values changes nothing for the other members.
   *
   * @throws IllegalArgumentException if the type is {@link MemberType#UNKNOWN}; nothing is
   *     published then
   */
  public static void publish(final ClusterGossiper gossiper, final MemberType type) {
    publish(gossiper, type, ClusterBehavior.supportedByThisBinary());
  }

  /**
   * Like {@link #publish(ClusterGossiper, MemberType)}, but with the given supported set, for tests
   * that act as another binary.
   */
  static void publish(
      final ClusterGossiper gossiper, final MemberType type, final ClusterBehavior supported) {
    if (type == MemberType.UNKNOWN) {
      throw new IllegalArgumentException(
          "Expected the type of this member, but got " + MemberType.UNKNOWN);
    }
    gossiper.put(ClusterBehaviorGossipKeys.MEMBER_TYPE, type);
    gossiper.put(ClusterBehaviorGossipKeys.SUPPORTED, supported);
  }
}
