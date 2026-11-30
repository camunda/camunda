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
   * The thread count of the broker-wide pool when the physical tenants have pools of their own: it
   * then only runs the actors that are not specific to a tenant (topology, health, cluster
   * configuration), so the partitions of the broker say nothing about its load. When the tenant
   * pools are disabled, the broker-wide pool also runs the actors of the partitions, and this is
   * the floor of the count derived from them. The pools of the physical tenants have no such
   * minimum: they only run the actors of their own partitions.
   */
  public static final int MIN_SHARED_THREAD_COUNT = 2;

  // null means not set; the pools are then sized from the partitions of the broker, see
  // ActorPoolSizing
  private @Nullable Integer cpuThreadCount;
  private @Nullable Integer ioThreadCount;
  // the thread counts of each tenant's pool are configured per tenant, see ActorPool
  private boolean physicalTenantActorPoolEnabled;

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

  public boolean isPhysicalTenantActorPoolEnabled() {
    return physicalTenantActorPoolEnabled;
  }

  public void setPhysicalTenantActorPoolEnabled(final boolean physicalTenantActorPoolEnabled) {
    this.physicalTenantActorPoolEnabled = physicalTenantActorPoolEnabled;
  }

  @Override
  public String toString() {
    return "ThreadsCfg{"
        + "cpuThreadCount="
        + cpuThreadCount
        + ", ioThreadCount="
        + ioThreadCount
        + ", physicalTenantActorPoolEnabled="
        + physicalTenantActorPoolEnabled
        + '}';
  }
}
