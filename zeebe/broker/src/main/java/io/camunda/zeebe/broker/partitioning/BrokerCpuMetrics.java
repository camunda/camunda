/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** Broker-wide gauges based on assigned replicas, independent of pool and sampler lifecycle. */
final class BrokerCpuMetrics implements AutoCloseable {
  private final MeterRegistry registry;
  private final List<Gauge> gauges;
  private final BigDecimal capacity;
  private final BigDecimal usable;
  private volatile BigDecimal allocated = BigDecimal.ZERO;

  BrokerCpuMetrics(
      final MeterRegistry registry, final BigDecimal capacity, final double reservedFraction) {
    this.registry = registry;
    this.capacity = capacity;
    // Use decimal configuration values so a budget exactly at capacity does not trigger an alert.
    usable = BigDecimal.ONE.subtract(BigDecimal.valueOf(reservedFraction)).multiply(capacity);
    gauges =
        List.of(
            MicrometerUtil.buildGauge(
                    BrokerCpuMetricsDoc.CAPACITY, () -> this.capacity.doubleValue())
                .register(registry),
            MicrometerUtil.buildGauge(BrokerCpuMetricsDoc.USABLE, () -> usable.doubleValue())
                .register(registry),
            MicrometerUtil.buildGauge(BrokerCpuMetricsDoc.ALLOCATED, () -> allocated.doubleValue())
                .register(registry),
            MicrometerUtil.buildGauge(
                    BrokerCpuMetricsDoc.OVERCOMMITTED,
                    () -> allocated.compareTo(usable) > 0 ? 1 : 0)
                .register(registry));
  }

  void update(final Map<String, Double> shares, final Map<String, Integer> localReplicaCounts) {
    BigDecimal total = BigDecimal.ZERO;
    for (final var entry : localReplicaCounts.entrySet()) {
      final var share = shares.get(entry.getKey());
      if (share != null) {
        total = total.add(BigDecimal.valueOf(share).multiply(BigDecimal.valueOf(entry.getValue())));
      }
    }
    allocated = total;
  }

  @Override
  public void close() {
    gauges.forEach(registry::remove);
  }
}
