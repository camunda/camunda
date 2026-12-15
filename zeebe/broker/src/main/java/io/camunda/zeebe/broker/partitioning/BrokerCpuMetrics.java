/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** Broker-wide gauges based on assigned replicas, independent of pool and sampler lifecycle. */
final class BrokerCpuMetrics implements AutoCloseable {
  private final MeterRegistry registry;
  private final List<Gauge> gauges;
  private final double usable;
  private volatile double allocated;

  BrokerCpuMetrics(
      final MeterRegistry registry, final int processors, final double reservedFraction) {
    this.registry = registry;
    // Use decimal configuration values so a budget exactly at capacity does not trigger an alert.
    usable =
        BigDecimal.ONE
            .subtract(BigDecimal.valueOf(reservedFraction))
            .multiply(BigDecimal.valueOf(processors))
            .doubleValue();
    gauges =
        List.of(
            Gauge.builder("camunda.cpu.budget.broker.capacity", this, ignored -> processors)
                .description("Processors available to the broker JVM.")
                .baseUnit("cpus")
                .register(registry),
            Gauge.builder("camunda.cpu.budget.broker.usable", this, m -> m.usable)
                .description("Broker CPU capacity after subtracting the reserved fraction.")
                .baseUnit("cpus")
                .register(registry),
            Gauge.builder("camunda.cpu.budget.broker.allocated", this, m -> m.allocated)
                .description("Sum of CPU budgets for all local tenant replicas.")
                .baseUnit("cpus")
                .register(registry),
            Gauge.builder(
                    "camunda.cpu.budget.broker.overcommitted",
                    this,
                    m -> m.allocated > m.usable ? 1 : 0)
                .description("One if allocated CPU exceeds usable broker capacity, zero otherwise.")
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
    allocated = total.doubleValue();
  }

  @Override
  public void close() {
    gauges.forEach(registry::remove);
  }
}
