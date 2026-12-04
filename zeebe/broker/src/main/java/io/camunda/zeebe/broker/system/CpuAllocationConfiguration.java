/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system;

import org.jspecify.annotations.NullMarked;

/** Broker-level CPU allocation settings bridged from {@code camunda.system.cpu-allocation.*}. */
@NullMarked
public record CpuAllocationConfiguration(boolean accountingEnabled) {

  private static final CpuAllocationConfiguration DISABLED = new CpuAllocationConfiguration(false);
  private static final CpuAllocationConfiguration ENABLED = new CpuAllocationConfiguration(true);

  public static CpuAllocationConfiguration disabled() {
    return DISABLED;
  }

  public static CpuAllocationConfiguration enabled() {
    return ENABLED;
  }
}
