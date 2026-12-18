/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;

/**
 * Decides from the SWIM membership view whether a zone is lost or recovered. One exists only while
 * this broker leads the system partition, for one term: its counts are local and are never carried
 * over to another leadership.
 */
@NullMarked
public final class ZoneLossDetector {

  private final ClusterMembershipService membership;
  private final long term;
  private Map<String, Set<MemberId>> expected;

  ZoneLossDetector(
      final ClusterMembershipService membership,
      final long term,
      final Map<String, Set<MemberId>> expected) {
    this.membership = membership;
    this.term = term;
    this.expected = expected;
  }

  /** The term of the system partition in which this broker leads and this detector runs. */
  public long term() {
    return term;
  }

  /**
   * Returns the brokers of each zone, the control zone included, ordered by zone: the expected ones
   * from the cluster configuration, and the alive ones from this broker's SWIM view.
   */
  public Map<String, ZoneBrokers> zones() {
    final Set<MemberId> reachable =
        membership.getMembers().stream()
            .filter(Member::isReachable)
            .map(Member::id)
            .collect(Collectors.toCollection(HashSet::new));
    reachable.add(membership.getLocalMember().id());

    final var zones = new TreeMap<String, ZoneBrokers>();
    expected.forEach(
        (zone, brokers) -> {
          final var alive = new HashSet<>(brokers);
          alive.retainAll(reachable);
          zones.put(zone, new ZoneBrokers(zone, brokers, alive));
        });
    return zones;
  }

  void onExpectedBrokers(final Map<String, Set<MemberId>> expected) {
    this.expected = expected;
  }
}
