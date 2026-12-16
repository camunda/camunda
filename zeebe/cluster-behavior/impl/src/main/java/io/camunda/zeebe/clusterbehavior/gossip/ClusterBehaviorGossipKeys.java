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

/** The keys under which members gossip the cluster behavior. */
public final class ClusterBehaviorGossipKeys {

  /**
   * The local view of the enabled capabilities, one per member. See {@link LocalViewGossip}.
   *
   * <p>Members that run other versions read this key, so never rename it once 8.11.0 is released.
   * See {@code ClusterBehaviorGossipCompatibilityTest}.
   */
  public static final MemberKey<ClusterBehavior> VIEW =
      GossipKey.member("clusterBehavior.view", new ClusterBehaviorGossipCodec());

  private ClusterBehaviorGossipKeys() {}
}
