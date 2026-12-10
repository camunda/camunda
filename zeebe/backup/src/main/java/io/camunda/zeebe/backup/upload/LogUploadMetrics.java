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
import java.time.InstantSource;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Micrometer metrics for continuous log uploads: lag in bytes and seconds, held local journal
 * bytes, uploaded objects/bytes, errors, and active store outage state.
 */
public final class LogUploadMetrics {

  private static final long UNKNOWN_TIMESTAMP = -1L;

  private final Counter errors;
  private final Counter uploadedBytes;
  private final Counter uploadedObjects;
  private final AtomicLong lagBytes = new AtomicLong();
  private final AtomicLong heldLogBytes = new AtomicLong();
  private final AtomicLong lagReferenceTimestampMillis = new AtomicLong(UNKNOWN_TIMESTAMP);
  private final AtomicLong outage = new AtomicLong();
  private final InstantSource clock;

  public LogUploadMetrics(final MeterRegistry registry, final InstantSource clock) {
    Objects.requireNonNull(registry, "registry");
    this.clock = Objects.requireNonNull(clock, "clock");
    errors =
        Counter.builder("zeebe.backup.log.upload.errors")
            .description("Number of failed continuous log upload attempts")
            .register(registry);
    uploadedBytes =
        Counter.builder("zeebe.backup.log.upload.bytes")
            .description("Total compressed segment bytes uploaded to the backup object store")
            .register(registry);
    uploadedObjects =
        Counter.builder("zeebe.backup.log.upload.objects")
            .description("Total .seg objects uploaded to the backup object store")
            .register(registry);
    Gauge.builder("zeebe.backup.log.upload.lag.bytes", lagBytes::get)
        .description("Committed journal bytes awaiting upload to the backup object store")
        .register(registry);
    Gauge.builder("zeebe.backup.log.upload.held.bytes", heldLogBytes::get)
        .description(
            "Local journal bytes retained ahead of the effective backup upload compaction boundary")
        .register(registry);
    Gauge.builder("zeebe.backup.log.upload.outage", outage::get)
        .description("1 while the backup object store is unreachable for log uploads, 0 otherwise")
        .register(registry);
    Gauge.builder("zeebe.backup.log.upload.lag.seconds", this::lagSeconds)
        .description("Estimated age in seconds of the oldest un-uploaded committed journal data")
        .register(registry);
  }

  public void recordError() {
    errors.increment();
  }

  public void recordUploaded(final long compressedBytes, final OptionalLong latestRecordTimestamp) {
    uploadedObjects.increment();
    if (compressedBytes > 0L) {
      uploadedBytes.increment(compressedBytes);
    }
    if (latestRecordTimestamp.isPresent() && latestRecordTimestamp.getAsLong() > 0L) {
      lagReferenceTimestampMillis.set(latestRecordTimestamp.getAsLong());
    }
  }

  /**
   * Updates backlog lag and held journal bytes using the wall clock as a fallback lag reference
   * when no oldest pending record timestamp is supplied.
   */
  public void recordLag(final long bytesUntilEnd, final long heldBytes) {
    recordLag(bytesUntilEnd, heldBytes, OptionalLong.empty());
  }

  /**
   * Updates backlog lag and held journal bytes. When {@code bytesUntilEnd == 0}, resets the lag
   * reference so idle caught-up partitions report {@code 0.0} seconds lag rather than drifting
   * upward with wall-clock time. When {@code oldestPendingTimestampMillis} is present and positive,
   * uses it directly so restarts and initial outages reflect the true age of the oldest un-uploaded
   * record rather than counting up from process startup.
   */
  public void recordLag(
      final long bytesUntilEnd,
      final long heldBytes,
      final OptionalLong oldestPendingTimestampMillis) {
    final long clampedLag = Math.max(0L, bytesUntilEnd);
    lagBytes.set(clampedLag);
    heldLogBytes.set(Math.max(0L, heldBytes));
    if (clampedLag == 0L) {
      lagReferenceTimestampMillis.set(UNKNOWN_TIMESTAMP);
    } else if (oldestPendingTimestampMillis.isPresent()
        && oldestPendingTimestampMillis.getAsLong() > 0L) {
      lagReferenceTimestampMillis.set(oldestPendingTimestampMillis.getAsLong());
    } else {
      lagReferenceTimestampMillis.compareAndSet(UNKNOWN_TIMESTAMP, clock.millis());
    }
  }

  public void setOutage(final boolean active) {
    outage.set(active ? 1L : 0L);
  }

  /** Current estimated upload lag in seconds; {@code 0.0} when caught up. */
  public double lagSeconds() {
    if (lagBytes.get() <= 0L) {
      return 0.0;
    }
    final long ref = lagReferenceTimestampMillis.get();
    if (ref == UNKNOWN_TIMESTAMP) {
      return 0.0;
    }
    return Math.max(0L, clock.millis() - ref) / 1000.0;
  }

  public long lagBytes() {
    return lagBytes.get();
  }

  public long heldLogBytes() {
    return heldLogBytes.get();
  }

  public boolean isOutage() {
    return outage.get() != 0L;
  }
}
