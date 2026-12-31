/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneRole;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

final class FailoverCfgTest {

  private static final ZoneCfg DATA_A = new ZoneCfg("zoneA", 3, 2, 1000);
  private static final ZoneCfg DATA_B = new ZoneCfg("zoneB", 3, 2, 500);
  private static final ZoneCfg CONTROL = new ZoneCfg("control", 1, 0, 1, ZoneRole.CONTROL);

  private final BrokerCfg brokerCfg = new BrokerCfg();

  @Test
  void shouldAcceptTwoEqualDataZonesAndAControlZone() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);

    // when / then
    assertThatCode(this::init).doesNotThrowAnyException();
  }

  @Test
  void shouldCheckNothingWhileDisabled() {
    // given an invalid shape and a negative window, but the controller is off
    givenCluster(DATA_A);
    failover().setEnabled(false);
    failover().setDetectionWindow(Duration.ofSeconds(-1));

    // when / then
    assertThatCode(this::init).doesNotThrowAnyException();
  }

  @Test
  void shouldRefuseWithoutTheSystemPartition() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    brokerCfg.getCluster().getSystemPartition().setEnabled(false);

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.cluster.system-partition.enabled");
  }

  @Test
  void shouldRefuseWithoutTheZoneAwareScheme() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    brokerCfg.getExperimental().getPartitioning().setScheme(Scheme.ROUND_ROBIN);

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.cluster.partitioning.scheme");
  }

  @Test
  void shouldRefuseWithoutAControlZone() {
    // given
    givenCluster(DATA_A, DATA_B);

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("two data zones and a control zone with exactly one broker")
        .hasMessageContaining("camunda.cluster.partitioning.zone-aware.zones")
        .hasMessageContaining("zoneA (DATA, 3 brokers)");
  }

  @Test
  void shouldRefuseThreeDataZones() {
    // given
    givenCluster(DATA_A, DATA_B, new ZoneCfg("zoneC", 3, 2, 100), CONTROL);

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("zoneC (DATA, 3 brokers)");
  }

  @Test
  void shouldRefuseAControlZoneWithMoreThanOneBroker() {
    // given
    givenCluster(DATA_A, DATA_B, new ZoneCfg("control", 2, 0, 1, ZoneRole.CONTROL));

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("control (CONTROL, 2 brokers)");
  }

  @Test
  void shouldRefuseADetectionWindowNotAboveTheSwimDeadTime() {
    // given a dead time of 1s + 3 * 100ms + 10s = 11.3s, and a margin of 10s
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setDetectionWindow(Duration.ofMillis(21_300));

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.cluster.failover.detection-window")
        .hasMessageContaining("PT11.3S");
  }

  @Test
  void shouldUseTheConfiguredSwimTimesForTheDeadTime() {
    // given a longer failure timeout makes the same window too short
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setDetectionWindow(Duration.ofSeconds(30));
    assertThatCode(this::init).doesNotThrowAnyException();
    brokerCfg.getCluster().getMembership().setFailureTimeout(Duration.ofSeconds(25));

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("detection-window");
  }

  @Test
  void shouldAcceptADetectionWindowAboveTheDeadTimeAndTheMargin() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setDetectionWindow(Duration.ofMillis(21_301));

    // when / then
    assertThatCode(this::init).doesNotThrowAnyException();
  }

  @Test
  void shouldRefuseANegativeDetectionWindow() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setDetectionWindow(Duration.ofSeconds(-1));

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.cluster.failover.detection-window must not be negative");
  }

  @Test
  void shouldRefuseANegativeRecoveryTimeWindow() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setRecoveryTimeWindow(Duration.ofSeconds(-1));

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.cluster.failover.recovery-time-window must not be negative");
  }

  @Test
  void shouldRefuseANegativeCooldown() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setCooldown(Duration.ofSeconds(-1));

    // when / then
    assertThatThrownBy(this::init)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.cluster.failover.cooldown must not be negative");
  }

  @Test
  void shouldAcceptNoRecoveryTimeWindowAndNoCooldown() {
    // given
    givenCluster(DATA_A, DATA_B, CONTROL);
    failover().setRecoveryTimeWindow(Duration.ZERO);
    failover().setCooldown(Duration.ZERO);

    // when / then
    assertThatCode(this::init).doesNotThrowAnyException();
  }

  private FailoverCfg failover() {
    return brokerCfg.getCluster().getFailover();
  }

  private void init() {
    failover().init(brokerCfg, "");
  }

  private void givenCluster(final ZoneCfg... zones) {
    final var cluster = brokerCfg.getCluster();
    cluster.getSystemPartition().setEnabled(true);
    cluster.setReplicationFactor(
        Math.max(1, List.of(zones).stream().mapToInt(ZoneCfg::numberOfReplicas).sum()));
    cluster.setClusterSize(List.of(zones).stream().mapToInt(ZoneCfg::numberOfBrokers).sum());
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    partitioning.setScheme(Scheme.ZONE_AWARE);
    partitioning.setZoneAware(new ZoneAwareCfg(List.of(zones)));
    failover().setEnabled(true);
  }
}
