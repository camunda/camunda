/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.raft.RaftRoleChangeListener;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the {@link ZoneLossDetector} on the leader of the system partition, and only there: only a
 * leader with a quorum can commit a decision, so a cut-off minority never fails a zone over. Every
 * leadership starts a new detector, which starts its counts from zero. It has to be registered as a
 * role change listener of the system partition's replica.
 */
@NullMarked
public final class RegionController extends Actor implements RaftRoleChangeListener {

  private static final Logger LOG = LoggerFactory.getLogger(RegionController.class);

  private final ClusterMembershipService membership;
  private @Nullable ZoneLossDetector detector;

  public RegionController(final ClusterMembershipService membership) {
    super("RegionController");
    this.membership = membership;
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

  /** Returns the detector while this broker leads the system partition. */
  public ActorFuture<Optional<ZoneLossDetector>> detector() {
    return actor.call(() -> Optional.ofNullable(detector));
  }

  private void startDetector(final long term) {
    if (detector != null && detector.term() == term) {
      return;
    }
    detector = new ZoneLossDetector(membership, term);
    LOG.info("Started the zone loss detector as leader of the system partition in term {}", term);
  }

  private void stopDetector() {
    if (detector != null) {
      LOG.info("Stopped the zone loss detector of term {}", detector.term());
      detector = null;
    }
  }
}
