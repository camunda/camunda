/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import io.camunda.zeebe.protocol.Protocol;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decides which started process instances are tracked: every n-th instance of each partition. A
 * sample answers the same question about the latency distribution as all instances, while the
 * tracked set is a fixed share of the load.
 *
 * <p>The counter is per partition, as a single one would only track some partitions when
 * sampleEvery and the partition count share a factor, because instances are distributed
 * round-robin.
 */
public final class InstanceSampler {

  private final int sampleEvery;
  private final ConcurrentHashMap<Integer, AtomicLong> startedPerPartition =
      new ConcurrentHashMap<>();

  /**
   * @param sampleEvery only every n-th started instance of each partition is tracked; 1 tracks
   *     every instance
   */
  public InstanceSampler(final int sampleEvery) {
    if (sampleEvery < 1) {
      throw new IllegalArgumentException("sampleEvery must be at least 1");
    }
    this.sampleEvery = sampleEvery;
  }

  /** Tracks every instance. */
  public static InstanceSampler everyInstance() {
    return new InstanceSampler(1);
  }

  /**
   * Tracks about {@code samplingPercentage} percent of the instances the starter creates at {@code
   * ratePerSecond}, and at least one per second, so a low load stays fully covered. Under
   * backpressure the starter creates fewer instances than configured, and proportionally fewer are
   * tracked.
   *
   * <p>Example: 300 instances per second at 10% is 30 tracked instances per second, so every 10th
   * instance is tracked.
   */
  public static InstanceSampler forRate(
      final double ratePerSecond, final double samplingPercentage) {
    final double percentage = Math.max(0, Math.min(100, samplingPercentage));
    final double trackedPerSecond = Math.max(1, Math.ceil(ratePerSecond * percentage / 100));
    return new InstanceSampler((int) Math.max(1, Math.floor(ratePerSecond / trackedPerSecond)));
  }

  /**
   * Counts a started instance towards its partition. Call it exactly once per started instance, as
   * every call advances the counter.
   *
   * @return whether this instance is tracked
   */
  public boolean registerStart(final long processInstanceKey) {
    final var started =
        startedPerPartition.computeIfAbsent(
            Protocol.decodePartitionId(processInstanceKey), partition -> new AtomicLong());
    return started.getAndIncrement() % sampleEvery == 0;
  }

  /** The share of the started instances that is tracked, in percent. */
  public double samplingPercentage() {
    return 100.0 / sampleEvery;
  }
}
