/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode;
import io.camunda.configuration.system.Actor;
import io.camunda.configuration.system.ActorPool;
import io.camunda.configuration.system.CpuAllocation;
import io.camunda.configuration.system.LegacyQueryApi;
import io.camunda.configuration.system.Restore;
import io.camunda.configuration.system.Upgrade;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

public class System {
  private static final String PREFIX = "camunda.system";

  private static final Set<String> LEGACY_CPU_THREAD_COUNT_PROPERTIES =
      Set.of("zeebe.broker.threads.cpuThreadCount");
  private static final Set<String> LEGACY_IO_THREAD_COUNT_PROPERTIES =
      Set.of("zeebe.broker.threads.ioThreadCount");
  private static final Set<String> LEGACY_CLOCK_CONTROLLED_PROPERTIES =
      Set.of("zeebe.clock.controlled");

  /**
   * Controls the number of non-blocking CPU threads in the broker-wide actor pool. When {@code
   * camunda.system.actor-pool.enabled} is true, this still sizes the shared pool for actors that
   * are not specific to a physical tenant; each tenant's pool is additional. WARNING: You should
   * never specify a value that is larger than the number of physical cores available. Good practice
   * is to leave 1-2 cores for IO threads and the operating system (it has to run somewhere). For
   * example, when running Zeebe on a machine which has 4 cores, a good value would be 2.
   *
   * <p>When not set and {@code camunda.system.actor-pool.enabled} is false, the broker derives the
   * value from the number of partitions assigned to it, with a minimum of 2. When it is true, the
   * value is not derived: the partition actors run on the pools of their tenants, so the shared
   * pool keeps the minimum of 2.
   */
  private @Nullable Integer cpuThreadCount;

  /**
   * Controls the number of IO threads in the broker-wide actor pool. These threads are used for
   * workloads that write data to disk. While writing, these threads are blocked which means that
   * they yield the CPU. When {@code camunda.system.actor-pool.enabled} is true, this still sizes
   * the shared pool for actors that are not specific to a physical tenant; each tenant's pool is
   * additional.
   *
   * <p>When not set and {@code camunda.system.actor-pool.enabled} is false, the broker derives the
   * value from the number of partitions assigned to it, with a minimum of 2. When it is true, the
   * value is not derived: the partition actors run on the pools of their tenants, so the shared
   * pool keeps the minimum of 2.
   */
  private @Nullable Integer ioThreadCount;

  /**
   * Controls whether the system clock or mutable one. When enabled, time progression can be
   * controlled programmatically for testing purposes.
   */
  private boolean clockControlled = false;

  @NestedConfigurationProperty private Actor actor = new Actor();
  @NestedConfigurationProperty private Upgrade upgrade = new Upgrade();
  @NestedConfigurationProperty private ActorPool actorPool = new ActorPool();
  @NestedConfigurationProperty private CpuAllocation cpuAllocation = new CpuAllocation();
  @NestedConfigurationProperty private Restore restore = new Restore();
  @NestedConfigurationProperty private LegacyQueryApi legacyQueryApi = new LegacyQueryApi();

  public @Nullable Integer getCpuThreadCount() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".cpu-thread-count",
        cpuThreadCount,
        Integer.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_CPU_THREAD_COUNT_PROPERTIES);
  }

  public void setCpuThreadCount(final @Nullable Integer cpuThreadCount) {
    this.cpuThreadCount = cpuThreadCount;
  }

  public @Nullable Integer getIoThreadCount() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".io-thread-count",
        ioThreadCount,
        Integer.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_IO_THREAD_COUNT_PROPERTIES);
  }

  public void setIoThreadCount(final @Nullable Integer ioThreadCount) {
    this.ioThreadCount = ioThreadCount;
  }

  public boolean getClockControlled() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".clock-controlled",
        clockControlled,
        Boolean.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_CLOCK_CONTROLLED_PROPERTIES);
  }

  public void setClockControlled(final boolean clockControlled) {
    this.clockControlled = clockControlled;
  }

  public Actor getActor() {
    return actor;
  }

  public void setActor(final Actor actor) {
    this.actor = actor;
  }

  public ActorPool getActorPool() {
    return actorPool;
  }

  public void setActorPool(final ActorPool actorPool) {
    this.actorPool = actorPool;
  }

  public CpuAllocation getCpuAllocation() {
    return cpuAllocation;
  }

  public void setCpuAllocation(final CpuAllocation cpuAllocation) {
    this.cpuAllocation = cpuAllocation;
  }

  public Upgrade getUpgrade() {
    return upgrade;
  }

  public void setUpgrade(final Upgrade upgrade) {
    this.upgrade = upgrade;
  }

  public Restore getRestore() {
    return restore;
  }

  public void setRestore(final Restore restore) {
    this.restore = restore;
  }

  public LegacyQueryApi getLegacyQueryApi() {
    return legacyQueryApi;
  }

  public void setLegacyQueryApi(final LegacyQueryApi legacyQueryApi) {
    this.legacyQueryApi = legacyQueryApi;
  }
}
