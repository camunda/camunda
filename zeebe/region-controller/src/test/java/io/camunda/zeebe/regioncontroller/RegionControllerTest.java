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
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.dynamic.config.state.BrokerState;
import io.camunda.zeebe.dynamic.config.state.BrokerState.State;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;

final class RegionControllerTest {

  private static final MemberId A_0 = MemberId.from("a", 0);
  private static final MemberId A_1 = MemberId.from("a", 1);
  private static final MemberId B_0 = MemberId.from("b", 0);
  private static final MemberId B_1 = MemberId.from("b", 1);
  private static final MemberId CONTROL_0 = MemberId.from("control", 0);

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final ClusterMembershipService membership = mock(ClusterMembershipService.class);
  private final RegionController controller = new RegionController(membership, Set.of("control"));

  @BeforeEach
  void setUp() {
    final var local = member(CONTROL_0, true);
    when(membership.getLocalMember()).thenReturn(local);
    when(membership.getMembers()).thenReturn(Set.of(local));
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

  @Test
  void shouldExpectTheBrokersOfEveryZoneThatTheConfigurationLists() {
    // given
    controller.onNewRole(Role.LEADER, 3);

    // when
    controller.onClusterConfigurationUpdated(
        configuration(
            Map.of(
                A_0, State.ACTIVE,
                A_1, State.ACTIVE,
                B_0, State.ACTIVE,
                B_1, State.ACTIVE,
                CONTROL_0, State.ACTIVE)));

    // then the control zone is a zone too
    assertThat(zones())
        .containsOnlyKeys("a", "b", "control")
        .hasEntrySatisfying("a", zone -> assertThat(zone.expected()).containsOnly(A_0, A_1))
        .hasEntrySatisfying("b", zone -> assertThat(zone.expected()).containsOnly(B_0, B_1))
        .hasEntrySatisfying("control", zone -> assertThat(zone.expected()).containsOnly(CONTROL_0));
  }

  @Test
  void shouldNotExpectABrokerThatLeft() {
    // given
    controller.onNewRole(Role.LEADER, 3);

    // when
    controller.onClusterConfigurationUpdated(
        configuration(Map.of(A_0, State.ACTIVE, A_1, State.LEFT)));

    // then
    assertThat(zones().get("a").expected()).containsOnly(A_0);
  }

  @Test
  void shouldExpectAJoiningBrokerOnceTheConfigurationListsIt() {
    // given
    controller.onNewRole(Role.LEADER, 3);
    controller.onClusterConfigurationUpdated(configuration(Map.of(A_0, State.ACTIVE)));

    // when
    controller.onClusterConfigurationUpdated(
        configuration(Map.of(A_0, State.ACTIVE, A_1, State.JOINING)));

    // then
    assertThat(zones().get("a").expected()).containsOnly(A_0, A_1);
  }

  @Test
  void shouldKeepTheExpectedBrokersForTheNextLeadership() {
    // given the configuration arrives while this broker does not lead
    controller.onClusterConfigurationUpdated(configuration(Map.of(A_0, State.ACTIVE)));

    // when
    controller.onNewRole(Role.LEADER, 3);

    // then
    assertThat(zones().get("a").expected()).containsOnly(A_0);
  }

  @Test
  void shouldCountTheExpectedBrokersThatSwimShowsReachableAsAlive() {
    // given a_1 is suspected and b_0 is gone from the view
    final var view = Set.of(member(CONTROL_0, true), member(A_0, true), member(A_1, false));
    when(membership.getMembers()).thenReturn(view);
    controller.onNewRole(Role.LEADER, 3);

    // when
    controller.onClusterConfigurationUpdated(
        configuration(
            Map.of(
                A_0, State.ACTIVE, A_1, State.ACTIVE, B_0, State.ACTIVE, CONTROL_0, State.ACTIVE)));

    // then
    assertThat(zones())
        .hasEntrySatisfying("a", zone -> assertThat(zone.alive()).containsOnly(A_0))
        .hasEntrySatisfying("b", zone -> assertThat(zone.alive()).isEmpty())
        .hasEntrySatisfying("control", zone -> assertThat(zone.alive()).containsOnly(CONTROL_0));
  }

  @Test
  void shouldClassifyTheExpectedBrokersFromTheSwimView() {
    // given
    final var view =
        new Member[] {
          member(CONTROL_0, true), member(A_0, true), member(A_1, false), member(B_1, false, false)
        };
    givenView(view);

    // when
    givenZones(A_0, A_1, B_0, B_1, CONTROL_0);

    // then
    assertThat(zones().get("a").brokers())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(A_0, BrokerHealth.ALIVE, A_1, BrokerHealth.SUSPECT));
    assertThat(zones().get("b").brokers())
        .containsExactlyInAnyOrderEntriesOf(Map.of(B_0, BrokerHealth.DEAD, B_1, BrokerHealth.DEAD));
  }

  @Test
  void shouldDeclareAZoneLostWhenAllItsBrokersAreDead() {
    // given
    givenView(member(CONTROL_0, true), member(A_0, true), member(A_1, true));

    // when
    givenZones(A_0, A_1, B_0, B_1, CONTROL_0);

    // then
    assertThat(zones().get("b").isLost()).isTrue();
    assertThat(zones().get("a").isLost()).isFalse();
    assertThat(zones().get("control").isLost()).isFalse();
  }

  @Test
  void shouldNotDeclareAZoneLostWhileABrokerIsSuspect() {
    // given
    givenView(member(CONTROL_0, true), member(B_1, false));

    // when
    givenZones(B_0, B_1, CONTROL_0);

    // then
    assertThat(zones().get("b").isLost()).isFalse();
  }

  @Test
  void shouldNotDeclareAZoneLostWhenOnlySomeOfItsBrokersAreDead() {
    // given
    givenView(member(CONTROL_0, true), member(B_1, true));

    // when
    givenZones(B_0, B_1, CONTROL_0);

    // then the loss is visible, but the zone is not lost
    assertThat(zones().get("b").alive()).containsOnly(B_1);
    assertThat(zones().get("b").isLost()).isFalse();
  }

  @Test
  void shouldReportTheControlZoneAsSuch() {
    // when
    givenZones(A_0, A_1, B_0, B_1, CONTROL_0);

    // then
    assertThat(zones().get("control").control()).isTrue();
    assertThat(zones().get("a").control()).isFalse();
    assertThat(zones().get("b").control()).isFalse();
  }

  @Test
  void shouldListTheLostDataZones() {
    // given the control zone and zone a are alive, zone b is gone
    givenView(member(CONTROL_0, true), member(A_0, true), member(A_1, true));

    // when
    givenZones(A_0, A_1, B_0, B_1, CONTROL_0);

    // then
    assertThat(detector().orElseThrow().lostDataZones()).containsExactly("b");
    assertThat(detector().orElseThrow().isControlZoneLost()).isFalse();
  }

  @Test
  void shouldNeverListTheControlZoneAsALostDataZone() {
    // given this broker leads from zone a, and the control zone is gone
    final var local = member(A_0, true);
    when(membership.getLocalMember()).thenReturn(local);
    givenView(local, member(A_1, true), member(B_0, true), member(B_1, true));

    // when
    givenZones(A_0, A_1, B_0, B_1, CONTROL_0);

    // then the control zone is lost, and no data zone is
    assertThat(zones().get("control").isLost()).isTrue();
    assertThat(detector().orElseThrow().isControlZoneLost()).isTrue();
    assertThat(detector().orElseThrow().lostDataZones()).isEmpty();
  }

  private Map<String, ZoneBrokers> zones() {
    return detector().orElseThrow().zones();
  }

  private static CurrentClusterConfiguration configuration(final Map<MemberId, State> brokers) {
    var configuration = CurrentClusterConfiguration.init();
    for (final var broker : brokers.entrySet()) {
      configuration =
          configuration.updateGlobalConfiguration(
              global ->
                  global.addMember(
                      broker.getKey(),
                      BrokerState.initializeAsActive().setState(broker.getValue())));
    }
    return configuration;
  }

  private static Member member(final MemberId id, final boolean reachable) {
    return member(id, reachable, true);
  }

  private static Member member(final MemberId id, final boolean reachable, final boolean active) {
    final var member = mock(Member.class);
    when(member.id()).thenReturn(id);
    when(member.isReachable()).thenReturn(reachable);
    when(member.isActive()).thenReturn(active);
    return member;
  }

  private void givenView(final Member... members) {
    when(membership.getMembers()).thenReturn(Set.of(members));
  }

  private void givenZones(final MemberId... brokers) {
    final var states = new HashMap<MemberId, State>();
    for (final var broker : brokers) {
      states.put(broker, State.ACTIVE);
    }
    controller.onNewRole(Role.LEADER, 3);
    controller.onClusterConfigurationUpdated(configuration(states));
  }

  private Optional<ZoneLossDetector> detector() {
    final var detector = controller.detector();
    scheduler.workUntilDone();
    return detector.join();
  }
}
