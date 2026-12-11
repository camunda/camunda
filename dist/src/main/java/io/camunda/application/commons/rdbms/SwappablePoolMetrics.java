/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import com.zaxxer.hikari.metrics.IMetricsTracker;
import com.zaxxer.hikari.metrics.MetricsTrackerFactory;
import com.zaxxer.hikari.metrics.PoolStats;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Reports the HikariCP metrics of every pool of a {@link SwappableDataSource} under one pool name,
 * so that they keep their name and tags when the data source moves to a new pool. While an old pool
 * drains, the gauges add up both pools.
 */
@NullMarked
final class SwappablePoolMetrics implements MetricsTrackerFactory, AutoCloseable {

  private final String poolName;
  private final MeterRegistry registry;
  private final Set<PoolStats> pools = ConcurrentHashMap.newKeySet();
  private final Object lock = new Object();
  private @Nullable IMetricsTracker tracker;
  private boolean closed;

  SwappablePoolMetrics(final String poolName, final MeterRegistry registry) {
    this.poolName = poolName;
    this.registry = registry;
  }

  @Override
  public IMetricsTracker create(final String ignoredPoolName, final PoolStats stats) {
    final IMetricsTracker shared;
    synchronized (lock) {
      if (closed) {
        return new IMetricsTracker() {};
      }
      if (tracker == null) {
        tracker = new MicrometerMetricsTrackerFactory(registry).create(poolName, new Combined());
      }
      shared = tracker;
      pools.add(stats);
    }
    return new PoolTracker(shared, stats);
  }

  /** Removes the metrics, once the data source and all its pools are closed. */
  @Override
  public void close() {
    final IMetricsTracker last;
    synchronized (lock) {
      closed = true;
      last = tracker;
      tracker = null;
    }
    pools.clear();
    if (last != null) {
      last.close();
    }
  }

  private int sum(final ToIntFunction<PoolStats> stat) {
    return pools.stream().mapToInt(stat).sum();
  }

  /** The statistics of all the open pools added up. */
  private final class Combined extends PoolStats {

    private Combined() {
      super(0);
    }

    @Override
    protected void update() {
      totalConnections = sum(PoolStats::getTotalConnections);
      idleConnections = sum(PoolStats::getIdleConnections);
      activeConnections = sum(PoolStats::getActiveConnections);
      pendingThreads = sum(PoolStats::getPendingThreads);
      maxConnections = sum(PoolStats::getMaxConnections);
      minConnections = sum(PoolStats::getMinConnections);
    }
  }

  /** Records a pool's events with the shared meters, and stops counting the pool once closed. */
  private final class PoolTracker implements IMetricsTracker {

    private final IMetricsTracker shared;
    private final PoolStats stats;

    private PoolTracker(final IMetricsTracker shared, final PoolStats stats) {
      this.shared = shared;
      this.stats = stats;
    }

    @Override
    public void recordConnectionCreatedMillis(final long connectionCreatedMillis) {
      shared.recordConnectionCreatedMillis(connectionCreatedMillis);
    }

    @Override
    public void recordConnectionAcquiredNanos(final long elapsedAcquiredNanos) {
      shared.recordConnectionAcquiredNanos(elapsedAcquiredNanos);
    }

    @Override
    public void recordConnectionUsageMillis(final long elapsedBorrowedMillis) {
      shared.recordConnectionUsageMillis(elapsedBorrowedMillis);
    }

    @Override
    public void recordConnectionTimeout() {
      shared.recordConnectionTimeout();
    }

    @Override
    public void close() {
      pools.remove(stats);
    }
  }
}
