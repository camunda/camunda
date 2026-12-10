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
 * throttling. Permits are granted in fair FIFO order so no caller starves. Permits are only taken
 * by {@link BackupCompressor} callers before an operation is handed to a worker thread and released
 * once it has finished, never across network I/O.
 */
public final class BackupCompressionBudget {

  private final Semaphore permits;
  private final int maxConcurrency;

  private BackupCompressionBudget(final int maxConcurrency) {
    if (maxConcurrency <= 0) {
      throw new IllegalArgumentException("Expected maxConcurrency > 0, got " + maxConcurrency);
    }
    this.maxConcurrency = maxConcurrency;
    permits = new Semaphore(maxConcurrency, true);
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

  void acquire() throws InterruptedException {
    permits.acquire();
  }

  void release() {
    permits.release();
  }

  int availablePermits() {
    return permits.availablePermits();
  }

  int queuedWorkers() {
    return permits.getQueueLength();
  }
}
