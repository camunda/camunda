/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.system;

import io.camunda.zeebe.util.Preconditions;
import org.jspecify.annotations.Nullable;

public class ActorPool {

  /**
   * Whether each physical tenant with partitions on this broker gets its own actor thread pool, in
   * addition to the shared pool sized by cpu-thread-count and io-thread-count of the system. This
   * switch applies to the whole broker. Experimental.
   */
  private boolean enabled = false;

  /**
   * The number of CPU-bound actor threads in each physical tenant's pool. If unset, the pool gets
   * one CPU thread per partition replica of that tenant assigned to this broker when the pool is
   * created. A physical tenant can override this value in its own configuration. An explicit value
   * must be positive when the pool is enabled. Experimental.
   */
  private @Nullable Integer cpuThreadCount;

  /**
   * The number of IO-bound actor threads in each physical tenant's pool. If unset, the pool gets
   * one IO thread per partition replica of that tenant assigned to this broker when the pool is
   * created. A physical tenant can override this value in its own configuration. An explicit value
   * must be positive when the pool is enabled. Experimental.
   */
  private @Nullable Integer ioThreadCount;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(final boolean enabled) {
    this.enabled = enabled;
  }

  public @Nullable Integer getCpuThreadCount() {
    return cpuThreadCount;
  }

  public void setCpuThreadCount(final @Nullable Integer cpuThreadCount) {
    this.cpuThreadCount = cpuThreadCount;
  }

  public @Nullable Integer getIoThreadCount() {
    return ioThreadCount;
  }

  public void setIoThreadCount(final @Nullable Integer ioThreadCount) {
    this.ioThreadCount = ioThreadCount;
  }

  public void validate() {
    if (!enabled) {
      return;
    }
    if (cpuThreadCount != null) {
      Preconditions.assertPositive(cpuThreadCount, "camunda.system.actor-pool.cpu-thread-count");
    }
    if (ioThreadCount != null) {
      Preconditions.assertPositive(ioThreadCount, "camunda.system.actor-pool.io-thread-count");
    }
  }
}
