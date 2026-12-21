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
import java.util.HashMap;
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
  private final Set<String> controlZones;
  private Map<String, Set<MemberId>> expected;

  ZoneLossDetector(
      final ClusterMembershipService membership,
      final long term,
      final Set<String> controlZones,
      final Map<String, Set<MemberId>> expected) {
    this.membership = membership;
    this.term = term;
    this.controlZones = controlZones;
    this.expected = expected;
  }

  /** The term of the system partition in which this broker leads and this detector runs. */
  public long term() {
    return term;
  }

  /**
   * Returns the expected brokers of each zone, the control zone included, ordered by zone, with
   * their health in this broker's SWIM view. Only the member id and the reachability count: the
   * broker info is published only once the partitions have started.
   */
  public Map<String, ZoneBrokers> zones() {
    final var view = new HashMap<MemberId, BrokerHealth>();
    for (final Member member : membership.getMembers()) {
      view.put(member.id(), healthOf(member));
    }
    view.put(membership.getLocalMember().id(), BrokerHealth.ALIVE);

    final var zones = new TreeMap<String, ZoneBrokers>();
    expected.forEach(
        (zone, brokers) -> {
          final var health = new HashMap<MemberId, BrokerHealth>();
          brokers.forEach(
              broker -> health.put(broker, view.getOrDefault(broker, BrokerHealth.DEAD)));
          zones.put(zone, new ZoneBrokers(zone, controlZones.contains(zone), health));
        });
    return zones;
  }

  /**
   * Returns the data zones that are lost. The control zone is never one of them: it holds no data,
   * so losing it never calls for a failover.
   */
  public Set<String> lostDataZones() {
    return zones().values().stream()
        .filter(zone -> !zone.control() && zone.isLost())
        .map(ZoneBrokers::zone)
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * Returns true if the control zone is lost. Its brokers vote in the system partition, so while it
   * is lost a further loss of a data zone leaves no quorum to decide on a failover: the automatic
   * failover is unavailable until the control zone is back.
   */
  public boolean isControlZoneLost() {
    return zones().values().stream().anyMatch(zone -> zone.control() && zone.isLost());
  }

  private static BrokerHealth healthOf(final Member member) {
    if (member.isReachable()) {
      return BrokerHealth.ALIVE;
    }
    return member.isActive() ? BrokerHealth.SUSPECT : BrokerHealth.DEAD;
  }

  void onExpectedBrokers(final Map<String, Set<MemberId>> expected) {
    this.expected = expected;
  }
}
