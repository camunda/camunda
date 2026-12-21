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
import java.util.List;
import org.junit.jupiter.api.Test;

final class ClusterCfgZoneRoleTest {

  private static final ZoneCfg DATA_A = new ZoneCfg("zoneA", 3, 2, 1000);
  private static final ZoneCfg DATA_B = new ZoneCfg("zoneB", 3, 2, 500);

  @Test
  void shouldAcceptTwoDataZonesAndAControlZone() {
    // given
    final var control = new ZoneCfg("control", 1, 0, 1, ZoneRole.CONTROL);

    // when / then
    assertThatCode(() -> init(DATA_A, DATA_B, control)).doesNotThrowAnyException();
  }

  @Test
  void shouldTreatAZoneWithoutRoleAsDataZone() {
    // given
    final var withoutRole = new ZoneCfg("zoneC", 1, 1, 1, null);

    // when / then
    assertThatCode(() -> init(DATA_A, withoutRole)).doesNotThrowAnyException();
  }

  @Test
  void shouldRejectADataZoneWithoutReplicas() {
    // given
    final var empty = new ZoneCfg("zoneC", 1, 0, 1, ZoneRole.DATA);

    // when / then
    assertThatThrownBy(() -> init(DATA_A, empty))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Zone 'zoneC' must have at least 1 broker and 1 replica");
  }

  @Test
  void shouldRejectAControlZoneWithReplicas() {
    // given
    final var control = new ZoneCfg("control", 1, 1, 1, ZoneRole.CONTROL);

    // when / then
    assertThatThrownBy(() -> init(DATA_A, control))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Control zone 'control' must have at least 1 broker and no replicas");
  }

  @Test
  void shouldRejectAControlZoneWithoutBrokers() {
    // given
    final var control = new ZoneCfg("control", 0, 0, 1, ZoneRole.CONTROL);

    // when / then
    assertThatThrownBy(() -> init(DATA_A, control))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Control zone 'control' must have at least 1 broker");
  }

  @Test
  void shouldRejectMoreThanOneControlZone() {
    // given
    final var control1 = new ZoneCfg("control1", 1, 0, 1, ZoneRole.CONTROL);
    final var control2 = new ZoneCfg("control2", 1, 0, 1, ZoneRole.CONTROL);

    // when / then
    assertThatThrownBy(() -> init(DATA_A, control1, control2))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("At most one zone can have the role control");
  }

  @Test
  void shouldRejectAClusterWithOnlyAControlZone() {
    // given
    final var control = new ZoneCfg("control", 1, 0, 1, ZoneRole.CONTROL);

    // when / then
    assertThatThrownBy(() -> init(control))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("At least one zone must have the role data");
  }

  private static void init(final ZoneCfg... zones) {
    final var brokerCfg = new BrokerCfg();
    final var partitioning = brokerCfg.getExperimental().getPartitioning();
    partitioning.setScheme(Scheme.ZONE_AWARE);
    partitioning.setZoneAware(new ZoneAwareCfg(List.of(zones)));

    final var cluster = brokerCfg.getCluster();
    cluster.setZone(zones[0].name());
    cluster.setClusterSize(List.of(zones).stream().mapToInt(ZoneCfg::numberOfBrokers).sum());
    cluster.setReplicationFactor(
        Math.max(1, List.of(zones).stream().mapToInt(ZoneCfg::numberOfReplicas).sum()));
    cluster.init(brokerCfg, "");
  }
}
