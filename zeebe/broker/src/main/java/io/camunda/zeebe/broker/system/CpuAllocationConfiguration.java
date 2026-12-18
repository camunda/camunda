/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system;

import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;

/** Broker-level CPU allocation settings bridged from {@code camunda.system.cpu-allocation.*}. */
@NullMarked
public sealed interface CpuAllocationConfiguration {

  static CpuAllocationConfiguration disabled() {
    return Disabled.INSTANCE;
  }

  static CpuAllocationConfiguration enabled(final Duration samplePeriod) {
    return enabled(samplePeriod, 0);
  }

  static CpuAllocationConfiguration enabled(
      final Duration samplePeriod, final double reservedFraction) {
    return new Enabled(samplePeriod, reservedFraction);
  }

  enum Disabled implements CpuAllocationConfiguration {
    INSTANCE
  }

  record Enabled(Duration samplePeriod, double reservedFraction)
      implements CpuAllocationConfiguration {
    public Enabled {
      Objects.requireNonNull(samplePeriod, "CPU sample period must not be null");
      if (samplePeriod.isZero() || samplePeriod.isNegative()) {
        throw new IllegalArgumentException("CPU sample period must be positive");
      }
      if (!Double.isFinite(reservedFraction) || reservedFraction < 0 || reservedFraction >= 1) {
        throw new IllegalArgumentException(
            "CPU reserved fraction must be in [0, 1), but was " + reservedFraction);
      }
    }
  }
}
