/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.cpu;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.scheduler.cpu.ThreadGroupCpuSampler.SampleRecorder;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages Micrometer meters for per-physical-tenant CPU budgets without adding any locks or
 * registry calls to the actor dispatch or sampling hot paths.
 *
 * <p>Each active tenant gets a lock-free {@link PoolMetrics} instance updated once per sample
 * period on the sampler thread via atomic counters and read lock-freely on metric scrapes.
 */
public final class CpuBudgetMetrics implements AutoCloseable {

  private static final double NANOS_TO_SECONDS = 1e-9;

  private final MeterRegistry registry;
  private final ConcurrentHashMap<String, RegisteredPool> registered = new ConcurrentHashMap<>();

  public CpuBudgetMetrics(final MeterRegistry registry) {
    this.registry = requireNonNull(registry, "registry");
  }

  /**
   * Returns the {@link PoolMetrics} for the given physical tenant, registering its meters if not
   * already present.
   */
  public PoolMetrics register(final String tenantId) {
    return registered
        .computeIfAbsent(
            tenantId,
            id -> {
              final var poolMetrics = new PoolMetrics();
              return new RegisteredPool(poolMetrics, registerMeters(id, poolMetrics));
            })
        .metrics();
  }

  /** Removes the meters registered for the given physical tenant, if any. */
  public void remove(final String tenantId) {
    registered.computeIfPresent(
        tenantId,
        (id, pool) -> {
          removeMeters(pool.meters());
          return null;
        });
  }

  @Override
  public void close() {
    registered.keySet().forEach(this::remove);
  }

  private List<Meter> registerMeters(final String tenantId, final PoolMetrics poolMetrics) {
    final var tenantTag = Tag.of(PartitionKeyNames.PHYSICAL_TENANT.asString(), tenantId);
    return List.of(
        MicrometerUtil.buildFunctionCounter(
                CpuBudgetMetricsDoc.USED, poolMetrics, PoolMetrics::usedSeconds, tenantTag)
            .register(registry),
        MicrometerUtil.buildGauge(
                CpuBudgetMetricsDoc.LIMIT, poolMetrics, PoolMetrics::limitCpus, tenantTag)
            .register(registry),
        MicrometerUtil.buildFunctionCounter(
                CpuBudgetMetricsDoc.DEBT, poolMetrics, PoolMetrics::debtSeconds, tenantTag)
            .register(registry),
        MicrometerUtil.buildFunctionCounter(
                CpuBudgetMetricsDoc.BLOCKED, poolMetrics, PoolMetrics::blockedSeconds, tenantTag)
            .register(registry),
        MicrometerUtil.buildFunctionCounter(
                CpuBudgetMetricsDoc.PERIODS, poolMetrics, PoolMetrics::periods, tenantTag)
            .register(registry),
        MicrometerUtil.buildFunctionCounter(
                CpuBudgetMetricsDoc.BLOCKED_PERIODS,
                poolMetrics,
                PoolMetrics::blockedPeriods,
                tenantTag)
            .register(registry));
  }

  private void removeMeters(final List<Meter> meters) {
    meters.forEach(registry::remove);
  }

  private record RegisteredPool(PoolMetrics metrics, List<Meter> meters) {}

  /**
   * Lock-free per-pool counters updated once per sample period on the sampler thread and read
   * without locking during scrapes.
   */
  public static final class PoolMetrics implements SampleRecorder {
    private final AtomicLong usedNanos = new AtomicLong();
    private final AtomicLong debtNanos = new AtomicLong();
    private final AtomicLong blockedNanos = new AtomicLong();
    private final AtomicLong periods = new AtomicLong();
    private final AtomicLong blockedPeriods = new AtomicLong();
    private final AtomicLong limitBits = new AtomicLong();

    private PoolMetrics() {}

    @Override
    public void record(
        final long usedNanos,
        final long generatedDebtNanos,
        final long blockedNanos,
        final boolean blocked) {
      periods.incrementAndGet();
      if (usedNanos > 0) {
        this.usedNanos.addAndGet(usedNanos);
      }
      if (generatedDebtNanos > 0) {
        debtNanos.addAndGet(generatedDebtNanos);
      }
      if (blocked) {
        blockedPeriods.incrementAndGet();
        if (blockedNanos > 0) {
          this.blockedNanos.addAndGet(blockedNanos);
        }
      }
    }

    public void setLimitCpus(final double cpus) {
      limitBits.set(Double.doubleToRawLongBits(cpus));
    }

    double usedSeconds() {
      return usedNanos.get() * NANOS_TO_SECONDS;
    }

    double debtSeconds() {
      return debtNanos.get() * NANOS_TO_SECONDS;
    }

    double blockedSeconds() {
      return blockedNanos.get() * NANOS_TO_SECONDS;
    }

    double periods() {
      return periods.get();
    }

    double blockedPeriods() {
      return blockedPeriods.get();
    }

    double limitCpus() {
      return Double.longBitsToDouble(limitBits.get());
    }
  }
}
