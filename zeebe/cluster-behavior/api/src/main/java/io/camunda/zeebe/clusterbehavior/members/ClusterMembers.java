/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.members;

import io.atomix.cluster.MemberId;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * The live members of the cluster, each with its type and the capabilities that it supports. The
 * coordinator reads them to decide when it can enable a new set of capabilities. Thread-safe; no
 * method blocks or throws.
 *
 * <p>A member is live while the membership protocol sees it as alive or suspect. The local member
 * is included. A member that is down, or that left the cluster, is not.
 *
 * <p>A member gives its type and its supported set as two separate values, so each can be missing
 * without the other. A member can therefore have a known type and no supported set. This is rare,
 * but the coordinator needs the type in that case too.
 *
 * <p>How the coordinator treats each member. A member that counts takes part in the check with its
 * supported set; a member that blocks stops the coordinator from enabling anything. A broker is in
 * the cluster configuration if {@code CurrentClusterConfiguration.liveMembers()} returns it, that
 * is if the configuration lists it in any state but {@code LEFT} or {@code UNINITIALIZED}. A broker
 * that a scale-down removed stays in the configuration as {@code LEFT}, so it doesn't block:
 *
 * <ul>
 *   <li>{@link MemberType#UNKNOWN}: blocks, with or without a supported set.
 *   <li>{@link MemberType#GATEWAY}: counts, or blocks if it has no supported set.
 *   <li>{@link MemberType#BROKER} in the cluster configuration: counts, or blocks if it has no
 *       supported set.
 *   <li>{@link MemberType#BROKER} not in the cluster configuration: doesn't count, with or without
 *       a supported set. An example is a broker that a pending scale-up adds.
 *   <li>A broker in the cluster configuration that is not in the snapshot, because it is down:
 *       blocks.
 * </ul>
 */
public interface ClusterMembers {

  /**
   * The live members, by member ID. The {@link ClusterMember#id()} of each value is its key. The
   * map is a copy, so later changes don't show in it.
   */
  Map<MemberId, ClusterMember> snapshot();

  /**
   * Calls the listener when the snapshot changes: a member joins or leaves, or the type or the
   * supported set of a member changes. A call carries nothing; it only tells the listener to read
   * the {@link #snapshot()} again. After a change, the listener is called at least once, and a
   * snapshot read in that call shows the change or a later state. Calls can be merged, and a call
   * can come when nothing changed, so the listener must not depend on the number or the order of
   * the calls.
   *
   * <p>Registering doesn't promise a call: register first, then read the snapshot, so that no
   * change is missed.
   *
   * @param executor runs every call, and must not block, for example the executor of the caller's
   *     actor
   * @param listener what to run on each call; usually it reads the snapshot again
   * @return the registration, which stops the calls when closed
   */
  Subscription subscribe(Executor executor, Runnable listener);

  /**
   * A listener registration. Closing it stops further calls; closing it twice has no effect. A call
   * can still come shortly after the close, for example one that the executor already holds, so the
   * listener must handle that.
   */
  interface Subscription extends AutoCloseable {

    @Override
    void close();
  }
}
