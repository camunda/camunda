/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.micrometer.core.instrument.Meter;
import org.jspecify.annotations.Nullable;

/** Broker-wide CPU capacity and allocation gauges, without per-tenant tags. */
public enum BrokerCpuMetricsDoc implements ExtendedMeterDocumentation {
  CAPACITY(
      "camunda.cpu.budget.broker.capacity",
      "CPUs available to the broker, capped by the container CPU quota when readable.",
      "cpus"),
  USABLE(
      "camunda.cpu.budget.broker.usable",
      "Broker CPU capacity after subtracting the reserved fraction.",
      "cpus"),
  ALLOCATED(
      "camunda.cpu.budget.broker.allocated",
      "Sum of CPU budgets for all local tenant replicas.",
      "cpus"),
  OVERCOMMITTED(
      "camunda.cpu.budget.broker.overcommitted",
      "One if allocated CPU exceeds usable broker capacity, zero otherwise.",
      null);

  private final String name;
  private final String description;
  private final @Nullable String baseUnit;

  BrokerCpuMetricsDoc(
      final String name, final String description, final @Nullable String baseUnit) {
    this.name = name;
    this.description = description;
    this.baseUnit = baseUnit;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public String getDescription() {
    return description;
  }

  @Override
  public Meter.Type getType() {
    return Meter.Type.GAUGE;
  }

  @Override
  public @Nullable String getBaseUnit() {
    return baseUnit;
  }
}
