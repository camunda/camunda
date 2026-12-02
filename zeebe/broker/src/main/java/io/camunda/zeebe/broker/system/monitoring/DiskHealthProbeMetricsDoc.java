/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.monitoring;

import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.micrometer.core.instrument.Meter;

public enum DiskHealthProbeMetricsDoc implements ExtendedMeterDocumentation {
  /** Time to fsync a small, freshly written file in the runtime directory */
  FSYNC_LATENCY {
    @Override
    public String getName() {
      return "zeebe.broker.disk.health.probe.fsync.latency";
    }

    @Override
    public Meter.Type getType() {
      return Meter.Type.TIMER;
    }

    @Override
    public String getDescription() {
      return "Time to fsync a small, freshly written file in the runtime directory";
    }
  }
}
