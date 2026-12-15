/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.util.concurrent.Semaphore;

/**
 * Broker-wide cap on concurrently running backup compression (zstd encoding and local staging).
 *
 * <p>Decouples compression concurrency from thread counts and object-store connection pools, so
 * parallel uploads across partitions or physical tenants cannot spike container CPU and trigger CFS
 * throttling. Permits are granted in fair FIFO order so no caller starves. A separate raw frame
 * budget lets C callers read ahead while C workers compress. Only the caller may take a raw frame
 * permit, always before compression, and neither permit is held across network I/O.
 */
public final class BackupCompressionBudget {

  private final Semaphore permits;
  private final Semaphore rawFramePermits;
  private final int maxConcurrency;

  private BackupCompressionBudget(final int maxConcurrency) {
    if (maxConcurrency <= 0) {
      throw new IllegalArgumentException("Expected maxConcurrency > 0, got " + maxConcurrency);
    }
    this.maxConcurrency = maxConcurrency;
    permits = new Semaphore(maxConcurrency, true);
    rawFramePermits = new Semaphore((int) Math.min(2L * maxConcurrency, Integer.MAX_VALUE), true);
  }

  /** Creates a budget sized for the JVM's available processors via {@link #defaultConcurrency}. */
  public static BackupCompressionBudget create() {
    return withConcurrency(defaultConcurrency(Runtime.getRuntime().availableProcessors()));
  }

  public static BackupCompressionBudget withConcurrency(final int maxConcurrency) {
    return new BackupCompressionBudget(maxConcurrency);
  }

  /**
   * Default broker-wide compression concurrency for the given CPU count: {@code max(1, cpus / 4)} —
   * 1 on 2–7 vCPU pods, 2 on 8–11 vCPU, 4 on 16 vCPU.
   */
  public static int defaultConcurrency(final int availableProcessors) {
    if (availableProcessors <= 0) {
      throw new IllegalArgumentException(
          "Expected availableProcessors > 0, got " + availableProcessors);
    }
    return Math.max(1, availableProcessors / 4);
  }

  public int maxConcurrency() {
    return maxConcurrency;
  }

  Semaphore compressionPermits() {
    return permits;
  }

  Semaphore rawFramePermits() {
    return rawFramePermits;
  }

  int availablePermits() {
    return permits.availablePermits();
  }

  int queuedWorkers() {
    return permits.getQueueLength();
  }
}
