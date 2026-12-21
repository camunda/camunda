/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.regioncontroller;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.RaftServer.Role;
import io.camunda.configuration.cluster.Zone;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneRole;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.regioncontroller.BrokerHealth;
import io.camunda.zeebe.regioncontroller.RegionController;
import io.camunda.zeebe.regioncontroller.ZoneBrokers;
import io.camunda.zeebe.regioncontroller.ZoneLossDetector;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The zone discovery of the region controller on a cluster over two and a half regions: two data
 * zones with three brokers each and a control zone with a single broker. The system partition has
 * five voters, two in each data zone and one in the control zone, so it keeps its quorum when one
 * zone is lost and its leader goes on deciding.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class ZoneDiscoveryIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(90);

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(7)
          .withPartitionsCount(3)
          .withReplicationFactor(4)
          .withEmbeddedGateway(true)
          .multiZone(
              List.of(
                  new Zone("zoneA", 3, 2, 3000),
                  new Zone("zoneB", 3, 2, 2000),
                  new Zone("control", 1, 0, 1000, ZoneRole.CONTROL)))
          .withBrokerConfig(
              broker ->
                  broker.withClusterConfig(
                      config -> {
                        config.getSystemPartition().setEnabled(true);
                        config.getFailover().setEnabled(true);
                      }))
          .build();

  @Test
  void shouldDiscoverEveryZoneWithItsBrokersAliveOnTheLeaderOnly() {
    // given
    cluster.awaitHealthyTopology();

    // when the system partition has elected a leader
    final var leader = awaitLeader();

    // then its detector sees every broker of every zone alive, and knows the control zone
    Awaitility.await("the leader sees all zones alive")
        .atMost(TIMEOUT)
        .untilAsserted(
            () -> {
              final var zones = zonesOf(leader);
              assertThat(zones).containsOnlyKeys("zoneA", "zoneB", "control");
              assertThat(zones.get("zoneA").expected()).hasSize(3);
              assertThat(zones.get("zoneB").expected()).hasSize(3);
              assertThat(zones.get("control").expected()).hasSize(1);
              assertThat(zones.values())
                  .allSatisfy(
                      zone -> {
                        assertThat(zone.alive()).hasSameSizeAs(zone.expected());
                        assertThat(zone.isLost()).isFalse();
                      });
              assertThat(zones.get("control").control()).isTrue();
              assertThat(zones.get("zoneA").control()).isFalse();
              assertThat(zones.get("zoneB").control()).isFalse();
            });

    // and no other broker runs a detector
    cluster.brokers().values().stream()
        .filter(broker -> broker != leader)
        .forEach(broker -> assertThat(detectorOf(broker)).isEmpty());
  }

  @Test
  void shouldDeclareADataZoneLostWhenAllItsBrokersAreStopped() {
    // given a leader that sees all zones alive
    cluster.awaitHealthyTopology();
    final var leader = awaitLeader();
    final var leaderZone = leader.nodeId().zone();
    final var lostZone =
        Stream.of("zoneA", "zoneB").filter(z -> !z.equals(leaderZone)).findFirst().orElseThrow();

    // when every broker of another data zone stops
    stopZone(lostZone);

    // then the zone is lost, with all its brokers still expected but dead
    Awaitility.await("the zone %s is lost".formatted(lostZone))
        .atMost(TIMEOUT)
        .untilAsserted(
            () -> {
              final var zones = zonesOf(leader);
              assertThat(zones.get(lostZone).isLost()).isTrue();
              assertThat(zones.get(lostZone).expected()).hasSize(3);
              assertThat(zones.get(lostZone).brokers().values()).containsOnly(BrokerHealth.DEAD);
              assertThat(detectorOf(leader).orElseThrow().lostDataZones())
                  .containsExactly(lostZone);
            });

    // and the control zone is still alive
    assertThat(detectorOf(leader).orElseThrow().isControlZoneLost()).isFalse();
  }

  @Test
  void shouldReportALostControlZoneButNeverAsALostDataZone() {
    // given
    cluster.awaitHealthyTopology();
    awaitLeader();

    // when the broker of the control zone stops, the leadership moves to a data zone
    stopZone("control");
    final var leader = awaitLeaderOutside("control");

    // then the new leader reports the control zone as lost, and no data zone
    Awaitility.await("the control zone is lost")
        .atMost(TIMEOUT)
        .untilAsserted(
            () -> {
              final var detector = detectorOf(leader).orElseThrow();
              assertThat(detector.isControlZoneLost()).isTrue();
              assertThat(detector.lostDataZones()).isEmpty();
            });
  }

  private void stopZone(final String zone) {
    cluster.brokers().entrySet().stream()
        .filter(entry -> zone.equals(entry.getKey().zone()))
        .forEach(entry -> entry.getValue().stop());
  }

  private TestStandaloneBroker awaitLeader() {
    return awaitLeaderOutside(null);
  }

  private TestStandaloneBroker awaitLeaderOutside(final @Nullable String stoppedZone) {
    return Awaitility.await("a broker leads the system partition and runs the detector")
        .atMost(TIMEOUT)
        .until(
            () ->
                cluster.brokers().values().stream()
                    .filter(broker -> !broker.nodeId().zone().equals(stoppedZone))
                    .filter(ZoneDiscoveryIT::leadsSystemPartition)
                    .filter(broker -> detectorOf(broker).isPresent())
                    .findFirst(),
            Optional::isPresent)
        .orElseThrow();
  }

  private static boolean leadsSystemPartition(final TestStandaloneBroker broker) {
    return broker
            .bean(Broker.class)
            .getBrokerContext()
            .getSystemPartition()
            .raftPartition()
            .getRole()
        == Role.LEADER;
  }

  private static Optional<ZoneLossDetector> detectorOf(final TestStandaloneBroker broker) {
    final RegionController controller =
        broker.bean(Broker.class).getBrokerContext().getRegionController();
    return controller.detector().join(10, TimeUnit.SECONDS);
  }

  private static Map<String, ZoneBrokers> zonesOf(final TestStandaloneBroker broker) {
    return detectorOf(broker).orElseThrow().zones();
  }
}
