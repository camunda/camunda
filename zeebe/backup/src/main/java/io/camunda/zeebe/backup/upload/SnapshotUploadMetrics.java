/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Micrometer metrics for background and on-demand {@link SnapshotArchive} uploads.
 *
 * <p>Tracks the age of the newest archived snapshot alongside error, byte, snapshot count, and
 * duration meters. Before any snapshot has succeeded on the current leader, the age reference is
 * anchored at the first admitted upload attempt, so broken snapshot archiving (including an attempt
 * that never runs, stalls, fails, or waits for cluster history that never becomes available)
 * surfaces as monotonically increasing staleness rather than remaining silently at {@code 0}.
 */
public final class SnapshotUploadMetrics implements AutoCloseable {

  private static final long UNKNOWN_TIMESTAMP = -1L;

  private final MeterRegistry registry;
  private final InstantSource clock;
  private final Counter errors;
  private final Counter uploadedBytes;
  private final Counter uploadedSnapshots;
  private final Timer uploadDuration;
  private final Gauge uploadedAgeSeconds;
  private final AtomicLong lastUploadedAtMillis = new AtomicLong(UNKNOWN_TIMESTAMP);
  private final AtomicLong firstAttemptAtMillis = new AtomicLong(UNKNOWN_TIMESTAMP);

  public SnapshotUploadMetrics(final MeterRegistry registry, final InstantSource clock) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.clock = Objects.requireNonNull(clock, "clock");
    errors =
        Counter.builder("zeebe.backup.snapshot.upload.errors")
            .description("Number of failed snapshot archive upload attempts")
            .register(registry);
    uploadedBytes =
        Counter.builder("zeebe.backup.snapshot.upload.bytes")
            .description("Total snapshot bytes uploaded to the backup object store")
            .register(registry);
    uploadedSnapshots =
        Counter.builder("zeebe.backup.snapshot.upload.snapshots")
            .description("Total snapshots uploaded to the backup object store")
            .register(registry);
    uploadDuration =
        Timer.builder("zeebe.backup.snapshot.upload.duration")
            .description("Time spent uploading a snapshot to the backup object store")
            .register(registry);
    uploadedAgeSeconds =
        Gauge.builder("zeebe.backup.snapshot.uploaded.age.seconds", this::uploadedAgeSeconds)
            .description("Seconds elapsed since the last snapshot was archived to the object store")
            .register(registry);
  }

  /** Counts a finished upload; snapshots that were already archived transferred nothing. */
  public void recordUploaded(
      final long bytes, final boolean alreadyPresent, final Duration duration) {
    Objects.requireNonNull(duration, "duration");
    if (!alreadyPresent) {
      uploadedSnapshots.increment();
      if (bytes > 0L) {
        uploadedBytes.increment(bytes);
      }
      uploadDuration.record(duration);
    }
  }

  /**
   * Sets the age reference to the upload time of the newest archived snapshot. The newest snapshot
   * may have been archived before a previously recorded older one, so the reference can move
   * backwards.
   */
  public void recordNewestUploadedAt(final Instant uploadedAt) {
    Objects.requireNonNull(uploadedAt, "uploadedAt");
    lastUploadedAtMillis.set(uploadedAt.toEpochMilli());
  }

  public void recordError() {
    errors.increment();
    firstAttemptAtMillis.compareAndSet(UNKNOWN_TIMESTAMP, clock.millis());
  }

  /**
   * Records that an upload attempt was admitted, before its reservation or its executor dispatch.
   * Starts the age reference, so an attempt that never runs, never finishes, fails, or is deferred
   * because a prerequisite such as cluster history is not available yet still surfaces as growing
   * staleness.
   */
  public void recordAttemptStarted() {
    firstAttemptAtMillis.compareAndSet(UNKNOWN_TIMESTAMP, clock.millis());
  }

  /** Seconds elapsed since the last archived snapshot, or {@code 0.0} before any upload attempt. */
  public double uploadedAgeSeconds() {
    final long uploadedMillis = lastUploadedAtMillis.get();
    final long referenceMillis =
        uploadedMillis != UNKNOWN_TIMESTAMP ? uploadedMillis : firstAttemptAtMillis.get();
    if (referenceMillis == UNKNOWN_TIMESTAMP) {
      return 0.0;
    }
    return Math.max(0L, clock.millis() - referenceMillis) / 1000.0;
  }

  public double errorCount() {
    return errors.count();
  }

  public double uploadedSnapshotCount() {
    return uploadedSnapshots.count();
  }

  public double uploadedByteCount() {
    return uploadedBytes.count();
  }

  @Override
  public void close() {
    registry.remove(errors);
    registry.remove(uploadedBytes);
    registry.remove(uploadedSnapshots);
    registry.remove(uploadDuration);
    registry.remove(uploadedAgeSeconds);
  }
}
