/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.members;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * A {@link ClusterMembers} for tests: the test sets the members, and each change calls every
 * listener once on its executor. Thread-safe.
 */
public final class InMemoryClusterMembers implements ClusterMembers {

  private final Map<MemberId, ClusterMember> members = new ConcurrentHashMap<>();
  private final Set<Registration> registrations = ConcurrentHashMap.newKeySet();

  /**
   * Adds a member with a supported set, or replaces the member with the same ID, then calls the
   * listeners.
   */
  public InMemoryClusterMembers put(
      final MemberId id, final MemberType type, final ClusterBehavior supported) {
    return put(new ClusterMember(id, type, Optional.of(supported)));
  }

  /**
   * Adds a member without a supported set, or replaces the member with the same ID, then calls the
   * listeners.
   */
  public InMemoryClusterMembers put(final MemberId id, final MemberType type) {
    return put(new ClusterMember(id, type, Optional.empty()));
  }

  /**
   * Removes the member, as when it goes down or leaves the cluster, then calls the listeners. Also
   * calls them if there was no such member.
   */
  public InMemoryClusterMembers remove(final MemberId id) {
    members.remove(id);
    callListeners();
    return this;
  }

  @Override
  public Map<MemberId, ClusterMember> snapshot() {
    return Map.copyOf(members);
  }

  @Override
  public Subscription subscribe(final Executor executor, final Runnable listener) {
    final var registration = new Registration(executor, listener);
    registrations.add(registration);
    return () -> registrations.remove(registration);
  }

  private InMemoryClusterMembers put(final ClusterMember member) {
    members.put(member.id(), member);
    callListeners();
    return this;
  }

  private void callListeners() {
    registrations.forEach(registration -> registration.executor.execute(registration.listener));
  }

  // not a record: two registrations of the same listener on the same executor must stay apart, so
  // that closing one keeps the other
  private static final class Registration {

    private final Executor executor;
    private final Runnable listener;

    private Registration(final Executor executor, final Runnable listener) {
      this.executor = executor;
      this.listener = listener;
    }
  }
}
