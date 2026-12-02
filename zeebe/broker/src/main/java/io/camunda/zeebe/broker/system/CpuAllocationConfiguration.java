/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Broker-level CPU allocation settings bridged from {@code camunda.system.cpu-allocation.*}. */
@NullMarked
public final class CpuAllocationConfiguration {

  private static final CpuAllocationConfiguration DISABLED = new CpuAllocationConfiguration(false);
  private static final CpuAllocationConfiguration ENABLED = new CpuAllocationConfiguration(true);

  private final boolean accountingEnabled;

  private CpuAllocationConfiguration(final boolean accountingEnabled) {
    this.accountingEnabled = accountingEnabled;
  }

  public static CpuAllocationConfiguration disabled() {
    return DISABLED;
  }

  public static CpuAllocationConfiguration enabled() {
    return ENABLED;
  }

  public boolean isAccountingEnabled() {
    return accountingEnabled;
  }

  @Override
  public int hashCode() {
    return Boolean.hashCode(accountingEnabled);
  }

  @Override
  public boolean equals(final @Nullable Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof final CpuAllocationConfiguration that)) {
      return false;
    }
    return accountingEnabled == that.accountingEnabled;
  }

  @Override
  public String toString() {
    return "CpuAllocationConfiguration{accountingEnabled=" + accountingEnabled + '}';
  }
}
