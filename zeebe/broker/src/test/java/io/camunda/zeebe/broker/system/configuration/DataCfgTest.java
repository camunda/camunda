/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

final class DataCfgTest {

  @Test
  void shouldUseDefaultFreeSpaceConfig() {
    // when
    final DataCfg dataCfg = new DataCfg();
    dataCfg.init(new BrokerCfg(), "/base");

    // then
    assertThat(dataCfg.getDisk().getFreeSpace().getProcessing()).isEqualTo(DataSize.ofGigabytes(2));
    assertThat(dataCfg.getDisk().getFreeSpace().getReplication())
        .isEqualTo(DataSize.ofGigabytes(1));
  }

  @Test
  void shouldOverrideWhenOldWatermarksConfigProvided() {
    // when
    final DataCfg dataCfg = new DataCfg();
    dataCfg.setDiskUsageMonitoringInterval(Duration.ofMinutes(5));
    dataCfg.setDiskUsageMonitoringEnabled(false);
    dataCfg.init(new BrokerCfg(), "/base");

    // then
    assertThat(dataCfg.getDisk().getMonitoringInterval()).isEqualTo(Duration.ofMinutes(5));
    assertThat(dataCfg.getDisk().isEnableMonitoring()).isFalse();
  }

  @Test
  void shouldUseSeparateRuntimeDirectoryAsRuntimeRoot() {
    // given
    final DataCfg dataCfg = new DataCfg();
    dataCfg.setDirectory("/base/data");
    dataCfg.setRuntimeDirectory("/base/runtime");

    // when
    final var runtimeRoot = dataCfg.getRuntimeRootDirectory();

    // then
    assertThat(runtimeRoot).isEqualTo(Path.of("/base/runtime"));
  }

  @Test
  void shouldUseDataDirectoryAsRuntimeRootWithoutSeparateRuntimeDirectory() {
    // given
    final DataCfg dataCfg = new DataCfg();
    dataCfg.setDirectory("/base/data");

    // when
    final var runtimeRoot = dataCfg.getRuntimeRootDirectory();

    // then
    assertThat(runtimeRoot).isEqualTo(Path.of("/base/data"));
  }

  @Test
  void shouldRejectSlowFlushThresholdBelowOneMillisecond() {
    // given
    final DataCfg dataCfg = new DataCfg();
    dataCfg.getDisk().setSlowFlushThreshold(Duration.ofNanos(999_999));

    // when + then
    assertThatThrownBy(() -> dataCfg.init(new BrokerCfg(), "/base"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected data.disk.slowFlushThreshold to be at least PT0.001S, but was PT0.000999999S");
  }

  @Test
  void shouldRejectHealthProbeIntervalBelowOneSecond() {
    // given
    final DataCfg dataCfg = new DataCfg();
    dataCfg.getDisk().getHealthProbe().setInterval(Duration.ofMillis(999));

    // when + then
    assertThatThrownBy(() -> dataCfg.init(new BrokerCfg(), "/base"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Expected data.disk.healthProbe.interval to be at least PT1S, but was PT0.999S");
  }
}
