/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.monitoring;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class DiskHealthProbeTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final RecordingAppender recorder = new RecordingAppender();
  private final Logger logger = (Logger) LogManager.getLogger("io.camunda.zeebe.broker.system");

  @TempDir private Path directory;

  @BeforeEach
  void setUp() {
    recorder.start();
    logger.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    logger.removeAppender(recorder);
    recorder.stop();
  }

  @Test
  void shouldRecordFsyncLatencyAndLeaveNoProbeFile() {
    // given
    try (final var probe = new DiskHealthProbe(directory, Duration.ofHours(1), meterRegistry)) {

      // when
      probe.probe();

      // then
      assertThat(fsyncLatency().count()).isOne();
      assertThat(directory).isEmptyDirectory();
      assertThat(recorder.getAppendedEvents())
          .noneMatch(event -> event.getLevel().isMoreSpecificThan(Level.WARN));
    }
  }

  @Test
  void shouldLogFailedProbeWhenDirectoryIsMissing() {
    // given
    final var missing = directory.resolve("missing");
    try (final var probe = new DiskHealthProbe(missing, Duration.ofHours(1), meterRegistry)) {

      // when
      probe.probe();

      // then
      assertThat(fsyncLatency().count()).isZero();
      assertThat(recorder.getAppendedEvents())
          .anySatisfy(
              event ->
                  assertThat(event.getMessage().getFormattedMessage())
                      .isEqualTo("Disk health probe of " + missing + " failed"));
    }
  }

  @Test
  void shouldLogFsyncAboveSlowThreshold() {
    // given
    try (final var probe = new DiskHealthProbe(directory, Duration.ofNanos(1), meterRegistry)) {

      // when
      probe.probe();

      // then
      assertThat(fsyncLatency().count()).isOne();
      assertThat(recorder.getAppendedEvents())
          .anySatisfy(
              event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getMessage().getFormattedMessage())
                    .startsWith("Disk health probe fsync in " + directory + " took")
                    .endsWith("which is above the slow threshold of PT0.000000001S");
              });
    }
  }

  @Test
  void shouldProbeRuntimeDirectoryWhenConfigured() {
    // given
    final var dataCfg = new DataCfg();
    dataCfg.setDirectory(directory.resolve("data").toString());
    dataCfg.setRuntimeDirectory(directory.resolve("runtime").toString());

    // when
    final var probeDirectory = DiskSpaceUsageMonitorActor.probeDirectory(dataCfg);

    // then
    assertThat(probeDirectory).isEqualTo(directory.resolve("runtime"));
  }

  @Test
  void shouldProbeDataDirectoryWithoutSeparateRuntimeDirectory() {
    // given
    final var dataCfg = new DataCfg();
    dataCfg.setDirectory(directory.resolve("data").toString());

    // when
    final var probeDirectory = DiskSpaceUsageMonitorActor.probeDirectory(dataCfg);

    // then
    assertThat(probeDirectory).isEqualTo(directory.resolve("data"));
  }

  private Timer fsyncLatency() {
    return meterRegistry.get(DiskHealthProbeMetricsDoc.FSYNC_LATENCY.getName()).timer();
  }
}
