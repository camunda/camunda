/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.broker.system.monitoring.DiskHealthProbe.ChannelOpener;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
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
  void shouldFsyncProbeFile() throws IOException {
    // given
    final var channel = mock(FileChannel.class);
    when(channel.write(any(ByteBuffer.class)))
        .thenAnswer(
            invocation -> {
              final ByteBuffer buffer = invocation.getArgument(0);
              final int written = buffer.remaining();
              buffer.position(buffer.limit());
              return written;
            });
    final ChannelOpener opener =
        file -> {
          Files.createFile(file);
          return channel;
        };

    try (final var probe =
        new DiskHealthProbe(directory, Duration.ofHours(1), meterRegistry, opener)) {

      // when
      probe.probe();

      // then
      verify(channel).force(true);
      assertThat(fsyncLatency().count()).isOne();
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

  private Timer fsyncLatency() {
    return meterRegistry.get(DiskHealthProbeMetricsDoc.FSYNC_LATENCY.getName()).timer();
  }
}
