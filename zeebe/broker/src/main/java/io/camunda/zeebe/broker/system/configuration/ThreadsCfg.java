/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import org.jspecify.annotations.Nullable;

public final class ThreadsCfg implements ConfigurationEntry {
  /**
   * The floor of the broker-wide pool, whatever the partitions of the broker decide. The pool runs
   * the actors that are not specific to a physical tenant (topology, health, cluster
   * configuration), so it keeps the previous default instead of following the partitions down to
   * one thread. The pools of the physical tenants have no such floor: they only run the actors of
   * their own partitions.
   */
  public static final int MIN_SHARED_THREAD_COUNT = 2;

  // null means not set; the scheduler then derives the count from the partitions of the broker
  private @Nullable Integer cpuThreadCount;
  private @Nullable Integer ioThreadCount;
  private TenantActorPoolCfg physicalTenantActorPool = TenantActorPoolCfg.DISABLED;

  public @Nullable Integer getCpuThreadCount() {
    return cpuThreadCount;
  }

  public void setCpuThreadCount(final @Nullable Integer cpuThreads) {
    cpuThreadCount = cpuThreads;
  }

  public @Nullable Integer getIoThreadCount() {
    return ioThreadCount;
  }

  public void setIoThreadCount(final @Nullable Integer ioThreads) {
    ioThreadCount = ioThreads;
  }

  public TenantActorPoolCfg getPhysicalTenantActorPool() {
    return physicalTenantActorPool;
  }

  public void setPhysicalTenantActorPool(final TenantActorPoolCfg physicalTenantActorPool) {
    this.physicalTenantActorPool = physicalTenantActorPool;
  }

  @Override
  public String toString() {
    return "ThreadsCfg{"
        + "cpuThreadCount="
        + cpuThreadCount
        + ", ioThreadCount="
        + ioThreadCount
        + ", physicalTenantActorPool="
        + physicalTenantActorPool
        + '}';
  }
}
