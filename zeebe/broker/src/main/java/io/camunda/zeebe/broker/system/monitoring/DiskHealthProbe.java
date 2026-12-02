/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.monitoring;

import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.util.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Measures the latency of fsync by writing a small file in the given directory, timing only the
 * {@code fsync} of that file, and deleting it again. Unlike the journal flush metrics, it produces
 * samples even when the broker is idle, so a degraded disk shows up before load hits it. Creating
 * and deleting the file are directory metadata operations and are deliberately excluded from the
 * measurement.
 *
 * <p>Each probe runs on its own virtual thread, so a blocking fsync never stalls an actor thread
 * and no platform thread sits idle between probes. If a probe hangs, no new probe is started;
 * instead each {@link #tick()} logs how long the probe has been running, so a stuck disk does not
 * go silent.
 */
@NullMarked
final class DiskHealthProbe implements AutoCloseable {

  static final String PROBE_FILE_NAME = ".disk-health-probe";
  private static final Logger LOG = Loggers.SYSTEM_LOGGER;

  private final Path probeFile;
  private final Duration slowThreshold;
  private final Timer fsyncLatency;
  private final ChannelOpener channelOpener;
  private final ExecutorService worker;
  private final byte[] payload = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);

  // only accessed from the thread calling tick()
  private @Nullable Future<?> inFlight;
  private long inFlightStartNanos;

  DiskHealthProbe(
      final Path directory, final Duration slowThreshold, final MeterRegistry meterRegistry) {
    this(
        directory,
        slowThreshold,
        meterRegistry,
        file -> FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
  }

  /** Lets tests observe the probe file's channel, e.g. that it is actually fsynced. */
  @VisibleForTesting
  DiskHealthProbe(
      final Path directory,
      final Duration slowThreshold,
      final MeterRegistry meterRegistry,
      final ChannelOpener channelOpener) {
    probeFile = directory.resolve(PROBE_FILE_NAME);
    this.slowThreshold = slowThreshold;
    this.channelOpener = channelOpener;
    final var latencyDoc = DiskHealthProbeMetricsDoc.FSYNC_LATENCY;
    fsyncLatency =
        Timer.builder(latencyDoc.getName())
            .description(latencyDoc.getDescription())
            .serviceLevelObjectives(latencyDoc.getTimerSLOs())
            .register(meterRegistry);
    worker =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("zeebe-disk-health-probe-", 0).factory());
  }

  /**
   * Starts a probe, unless the previous one is still running, in which case it logs how long it has
   * been running. Must always be called from the same thread.
   */
  void tick() {
    if (inFlight != null && !inFlight.isDone()) {
      final var running = Duration.ofNanos(System.nanoTime() - inFlightStartNanos);
      if (running.compareTo(slowThreshold) > 0) {
        LOG.warn(
            "Disk health probe of {} is still running after {}ms, which is above the slow threshold of {}",
            probeFile.getParent(),
            running.toMillis(),
            slowThreshold);
      }
      return;
    }

    inFlightStartNanos = System.nanoTime();
    inFlight = worker.submit(this::probe);
  }

  /** Runs one probe synchronously on the calling thread. */
  void probe() {
    final long fsyncNanos;
    try {
      fsyncNanos = writeAndSync();
    } catch (final IOException | RuntimeException e) {
      LOG.warn("Disk health probe of {} failed", probeFile.getParent(), e);
      return;
    }

    fsyncLatency.record(fsyncNanos, TimeUnit.NANOSECONDS);
    // compare as Durations: toNanos() overflows for thresholds above ~292 years
    if (Duration.ofNanos(fsyncNanos).compareTo(slowThreshold) > 0) {
      LOG.warn(
          "Disk health probe fsync in {} took {}ms, which is above the slow threshold of {}",
          probeFile.getParent(),
          TimeUnit.NANOSECONDS.toMillis(fsyncNanos),
          slowThreshold);
    } else {
      LOG.trace(
          "Disk health probe fsync in {} took {}ms",
          probeFile.getParent(),
          TimeUnit.NANOSECONDS.toMillis(fsyncNanos));
    }
  }

  /** Returns how long the fsync took, in nanoseconds. */
  private long writeAndSync() throws IOException {
    final long fsyncNanos;
    Files.deleteIfExists(probeFile);
    try (final var channel = channelOpener.open(probeFile)) {
      final var buffer = ByteBuffer.wrap(payload);
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
      final long startNanos = System.nanoTime();
      channel.force(true);
      fsyncNanos = System.nanoTime() - startNanos;
    }
    Files.delete(probeFile);
    return fsyncNanos;
  }

  @Override
  public void close() {
    worker.shutdownNow();
  }

  /** Creates the probe file and opens it for writing. */
  @FunctionalInterface
  interface ChannelOpener {
    FileChannel open(Path file) throws IOException;
  }
}
