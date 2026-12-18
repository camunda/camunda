/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;

final class RegionControllerTest {

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final RegionController controller =
      new RegionController(mock(ClusterMembershipService.class));

  @BeforeEach
  void setUp() {
    scheduler.submitActor(controller);
    scheduler.workUntilDone();
  }

  @Test
  void shouldRunNoDetectorBeforeARoleIsKnown() {
    assertThat(detector()).isEmpty();
  }

  @Test
  void shouldStartTheDetectorWhenItBecomesLeader() {
    // when
    controller.onNewRole(Role.LEADER, 3);

    // then
    assertThat(detector()).hasValueSatisfying(d -> assertThat(d.term()).isEqualTo(3));
  }

  @ParameterizedTest
  @EnumSource(value = Role.class, names = "LEADER", mode = Mode.EXCLUDE)
  void shouldStopTheDetectorWhenItLosesTheLeadership(final Role role) {
    // given
    controller.onNewRole(Role.LEADER, 3);

    // when
    controller.onNewRole(role, 4);

    // then
    assertThat(detector()).isEmpty();
  }

  @Test
  void shouldStartANewDetectorForANewLeadership() {
    // given
    controller.onNewRole(Role.LEADER, 3);
    final var first = detector().orElseThrow();
    controller.onNewRole(Role.FOLLOWER, 4);

    // when
    controller.onNewRole(Role.LEADER, 5);

    // then the new leader does not inherit the counts of the earlier one
    assertThat(detector()).hasValueSatisfying(d -> assertThat(d).isNotSameAs(first));
  }

  private Optional<ZoneLossDetector> detector() {
    final var detector = controller.detector();
    scheduler.workUntilDone();
    return detector.join();
  }
}
