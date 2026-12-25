/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.metrics;

import static io.camunda.zeebe.engine.metrics.EngineMetricsDoc.ACTIVATABLE_JOBS;

import io.camunda.zeebe.util.micrometer.StatefulGauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.jspecify.annotations.NullMarked;

/**
 * Exports the number of activatable jobs on this partition: entries in the activatable job indexes
 * that are not yet activated or pushed to a worker.
 */
@NullMarked
public final class ActivatableJobsMetrics {

  private final StatefulGauge activatableJobs;

  public ActivatableJobsMetrics(final MeterRegistry meterRegistry) {
    activatableJobs =
        StatefulGauge.builder(ACTIVATABLE_JOBS.getName())
            .description(ACTIVATABLE_JOBS.getDescription())
            .register(meterRegistry);
  }

  /**
   * Sets the gauge to an absolute value. Only call this from the stream-processing actor (for
   * example, on recovery); calling it from elsewhere risks incorrect values due to race conditions.
   */
  public void setActivatableJobs(final long count) {
    activatableJobs.set(count);
  }

  /**
   * Adds a signed delta to the gauge. Only call this from the stream-processing actor, which
   * serialises the read-modify-write of {@link StatefulGauge#value()}.
   */
  public void add(final long delta) {
    activatableJobs.set((long) activatableJobs.value() + delta);
  }
}
