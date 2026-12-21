/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftRoleChangeListener;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.dynamic.config.ClusterConfigurationUpdateNotifier.ClusterConfigurationUpdateListener;
import io.camunda.zeebe.dynamic.config.state.BrokerState.State;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the {@link ZoneLossDetector} on the leader of the system partition, and only there: only a
 * leader with a quorum can commit a decision, so a cut-off minority never fails a zone over. Every
 * leadership starts a new detector, which starts its counts from zero. It has to be registered as a
 * role change listener of the system partition's replica, and as a listener of the cluster
 * configuration, which says which brokers each zone has.
 */
@NullMarked
public final class RegionController extends Actor
    implements RaftRoleChangeListener, ClusterConfigurationUpdateListener {

  private static final Logger LOG = LoggerFactory.getLogger(RegionController.class);

  private final ClusterMembershipService membership;
  private final Set<String> controlZones;
  private Map<String, Set<MemberId>> expected = Map.of();
  private @Nullable ZoneLossDetector detector;

  /**
   * @param controlZones the zones with the control role, which hold no data
   */
  public RegionController(
      final ClusterMembershipService membership, final Set<String> controlZones) {
    super("RegionController");
    this.membership = membership;
    this.controlZones = Set.copyOf(controlZones);
  }

  @Override
  protected void onActorClosing() {
    stopDetector();
  }

  @Override
  public void onNewRole(final Role newRole, final long newTerm) {
    actor.run(
        () -> {
          if (newRole == Role.LEADER) {
            startDetector(newTerm);
          } else {
            stopDetector();
          }
        });
  }

  @Override
  public void onClusterConfigurationUpdated(final CurrentClusterConfiguration configuration) {
    if (configuration.isUninitialized()) {
      return;
    }
    final var brokers = expectedBrokers(configuration);
    actor.run(
        () -> {
          expected = brokers;
          if (detector != null) {
            detector.onExpectedBrokers(brokers);
          }
        });
  }

  /** Returns the detector while this broker leads the system partition. */
  public ActorFuture<Optional<ZoneLossDetector>> detector() {
    return actor.call(() -> Optional.ofNullable(detector));
  }

  private void startDetector(final long term) {
    if (detector != null && detector.term() == term) {
      return;
    }
    detector = new ZoneLossDetector(membership, term, controlZones, expected);
    LOG.info("Started the zone loss detector as leader of the system partition in term {}", term);
  }

  /**
   * The brokers of each zone that the configuration lists. A broker that left through a change is
   * no longer expected, and a joining one is expected as soon as the configuration lists it. A
   * broker without a zone belongs to no zone that can be lost.
   */
  private static Map<String, Set<MemberId>> expectedBrokers(
      final CurrentClusterConfiguration configuration) {
    return configuration.globalConfiguration().members().entrySet().stream()
        .filter(member -> member.getValue().state() != State.LEFT)
        .map(Map.Entry::getKey)
        .filter(member -> member.zone() != null)
        .collect(Collectors.groupingBy(MemberId::zone, Collectors.toUnmodifiableSet()));
  }

  private void stopDetector() {
    if (detector != null) {
      LOG.info("Stopped the zone loss detector of term {}", detector.term());
      detector = null;
    }
  }
}
