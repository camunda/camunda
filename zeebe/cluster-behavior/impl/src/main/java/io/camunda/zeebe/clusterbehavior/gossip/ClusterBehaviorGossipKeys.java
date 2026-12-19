/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import io.camunda.zeebe.cluster.gossip.GossipKey;
import io.camunda.zeebe.cluster.gossip.MemberKey;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.members.MemberType;

/**
 * The keys under which members gossip the cluster behavior, and their type.
 *
 * <p>Members that run other versions read these keys, so never rename them once 8.11.0 is released.
 * See {@code ClusterBehaviorGossipCompatibilityTest}.
 */
public final class ClusterBehaviorGossipKeys {

  /** The local view of the enabled capabilities, one per member. See {@link LocalViewGossip}. */
  public static final MemberKey<ClusterBehavior> VIEW =
      GossipKey.member("clusterBehavior.view", new ClusterBehaviorGossipCodec());

  /**
   * What the member is. See {@link MemberGossip}.
   *
   * <p>It is not under the {@code clusterBehavior.} prefix, because the type of a member is not
   * specific to the cluster behavior, and other components may read it later.
   */
  public static final MemberKey<MemberType> MEMBER_TYPE =
      GossipKey.member("memberType", new MemberTypeGossipCodec());

  /** The set that the binary of the member supports. See {@link MemberGossip}. */
  public static final MemberKey<ClusterBehavior> SUPPORTED =
      GossipKey.member("clusterBehavior.supported", new ClusterBehaviorGossipCodec());

  private ClusterBehaviorGossipKeys() {}
}
