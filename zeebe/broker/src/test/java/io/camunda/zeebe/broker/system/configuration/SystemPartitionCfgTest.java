/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

final class SystemPartitionCfgTest {

  @Test
  void shouldBeDisabledWithDefaults() {
    // when
    final var systemPartition = readConfig(Map.of());

    // then
    assertThat(systemPartition.isEnabled()).isFalse();
    assertThat(systemPartition.getLogSegmentSize()).isEqualTo(DataSize.ofMegabytes(32));
    assertThat(systemPartition.getElectionTimeout()).isEqualTo(Duration.ofMillis(2500));
    assertThat(systemPartition.getHeartbeatInterval()).isEqualTo(Duration.ofMillis(250));
    assertThat(systemPartition.isPriorityElectionEnabled()).isTrue();
  }

  @Test
  void shouldReadConfiguredValues() {
    // given
    final var environment =
        Map.of(
            "zeebe.broker.cluster.systemPartition.enabled", "true",
            "zeebe.broker.cluster.systemPartition.logSegmentSize", "16MB",
            "zeebe.broker.cluster.systemPartition.electionTimeout", "5s",
            "zeebe.broker.cluster.systemPartition.heartbeatInterval", "500ms",
            "zeebe.broker.cluster.systemPartition.priorityElectionEnabled", "false");

    // when
    final var systemPartition = readConfig(environment);

    // then
    assertThat(systemPartition.isEnabled()).isTrue();
    assertThat(systemPartition.getLogSegmentSize()).isEqualTo(DataSize.ofMegabytes(16));
    assertThat(systemPartition.getElectionTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(systemPartition.getHeartbeatInterval()).isEqualTo(Duration.ofMillis(500));
    assertThat(systemPartition.isPriorityElectionEnabled()).isFalse();
  }

  @Test
  void shouldRejectLogSegmentSmallerThanMaxMessageSizeOfTheNetwork() {
    // given
    final var environment =
        Map.of(
            "zeebe.broker.cluster.systemPartition.enabled", "true",
            "zeebe.broker.cluster.systemPartition.logSegmentSize", "8MB",
            "zeebe.broker.network.maxMessageSize", "16MB");

    // when - then
    assertThatCode(() -> readConfig(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("log segment size");
  }

  @Test
  void shouldRejectElectionTimeoutNotGreaterThanHeartbeatInterval() {
    // given
    final var environment =
        Map.of(
            "zeebe.broker.cluster.systemPartition.enabled", "true",
            "zeebe.broker.cluster.systemPartition.electionTimeout", "250ms",
            "zeebe.broker.cluster.systemPartition.heartbeatInterval", "250ms");

    // when - then
    assertThatCode(() -> readConfig(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("election timeout");
  }

  @Test
  void shouldRejectHeartbeatIntervalBelowOneMillisecond() {
    // given
    final var environment =
        Map.of(
            "zeebe.broker.cluster.systemPartition.enabled", "true",
            "zeebe.broker.cluster.systemPartition.heartbeatInterval", "0ms");

    // when - then
    assertThatCode(() -> readConfig(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("heartbeat interval");
  }

  @Test
  void shouldRejectElectionTimeoutBelowOneMillisecond() {
    // given
    final var environment =
        Map.of(
            "zeebe.broker.cluster.systemPartition.enabled", "true",
            "zeebe.broker.cluster.systemPartition.electionTimeout", "0ms",
            "zeebe.broker.cluster.systemPartition.heartbeatInterval", "0ms");

    // when - then
    assertThatCode(() -> readConfig(environment))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at least 1ms");
  }

  @Test
  void shouldNotValidateWhenDisabled() {
    // given
    final var environment =
        Map.of(
            "zeebe.broker.cluster.systemPartition.logSegmentSize", "8MB",
            "zeebe.broker.network.maxMessageSize", "16MB");

    // when - then
    assertThatCode(() -> readConfig(environment)).doesNotThrowAnyException();
  }

  private static SystemPartitionCfg readConfig(final Map<String, String> environment) {
    return TestConfigReader.readConfig("empty", environment).getCluster().getSystemPartition();
  }
}
