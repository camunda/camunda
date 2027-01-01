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

import io.atomix.cluster.ClusterMembershipEvent;
import io.atomix.cluster.ClusterMembershipEventListener;
import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.clusterbehavior.members.ClusterMember;
import io.camunda.zeebe.clusterbehavior.members.ClusterMembers;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link ClusterMembers} of a running cluster. The members come from the membership service,
 * and the type and supported set of each member from what it published with {@link MemberGossip}.
 *
 * <p>It calls the listeners when a member joins or leaves, and when a member publishes another type
 * or supported set. Other changes of a member call no listener: a member that becomes suspect is
 * still live, and the broker changes other properties of its member often.
 *
 * <p>It works before and after the cluster starts; before, the only member is the local one. It
 * doesn't own the membership service or the gossiper, so closing it only stops following their
 * changes.
 */
public final class GossipClusterMembers implements ClusterMembers, AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(GossipClusterMembers.class);

  private final ClusterMembershipService membershipService;
  private final ClusterGossiper gossiper;
  private final ClusterMembershipEventListener membershipListener = this::onMembershipEvent;
  private final List<Registration> registrations = new CopyOnWriteArrayList<>();
  private final List<io.camunda.zeebe.cluster.gossip.Subscription> gossipSubscriptions;
  private final AtomicBoolean closed = new AtomicBoolean();

  /**
   * Starts following the members and their published values.
   *
   * @param gossiper the gossiper of the local member, on the given membership service
   */
  public GossipClusterMembers(
      final ClusterMembershipService membershipService, final ClusterGossiper gossiper) {
    this.membershipService = membershipService;
    this.gossiper = gossiper;
    membershipService.addListener(membershipListener);
    // the gossiper calls these on its own thread; that is fine, as they only hand the call over to
    // the executor of each listener
    gossipSubscriptions =
        List.of(
            gossiper.subscribe(MEMBER_TYPE, Runnable::run, (member, type) -> callListeners()),
            gossiper.subscribe(SUPPORTED, Runnable::run, (member, supported) -> callListeners()));
  }

  @Override
  public Map<MemberId, ClusterMember> snapshot() {
    // the membership service lists the local member only once the cluster has started
    return Stream.concat(
            membershipService.getMembers().stream(), Stream.of(membershipService.getLocalMember()))
        .map(Member::id)
        .distinct()
        .collect(Collectors.toUnmodifiableMap(Function.identity(), this::read));
  }

  @Override
  public Subscription subscribe(final Executor executor, final Runnable listener) {
    final var registration = new Registration(executor, listener);
    registrations.add(registration);
    return registration;
  }

  /** Stops calling the listeners. Closing it twice has no effect. */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    membershipService.removeListener(membershipListener);
    gossipSubscriptions.forEach(io.camunda.zeebe.cluster.gossip.Subscription::close);
  }

  private ClusterMember read(final MemberId id) {
    final var type = gossiper.get(MEMBER_TYPE, id).orElse(MemberType.UNKNOWN);
    return new ClusterMember(id, type, gossiper.get(SUPPORTED, id));
  }

  private void onMembershipEvent(final ClusterMembershipEvent event) {
    switch (event.type()) {
      case MEMBER_ADDED, MEMBER_REMOVED -> callListeners();
      // the published values come through the gossiper
      default -> {}
    }
  }

  private void callListeners() {
    registrations.forEach(Registration::call);
  }

  // not a record: two registrations of the same listener on the same executor must stay apart, so
  // that closing one keeps the other
  private final class Registration implements Subscription {

    private final Executor executor;
    private final Runnable listener;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Registration(final Executor executor, final Runnable listener) {
      this.executor = executor;
      this.listener = listener;
    }

    private void call() {
      try {
        executor.execute(this::run);
      } catch (final RuntimeException e) {
        // the other listeners must still be called
        LOG.warn("Failed to tell a listener that the cluster members changed", e);
      }
    }

    private void run() {
      if (!closed.get()) {
        listener.run();
      }
    }

    @Override
    public void close() {
      closed.set(true);
      registrations.remove(this);
    }
  }
}
