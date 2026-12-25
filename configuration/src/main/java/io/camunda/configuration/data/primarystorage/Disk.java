/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data.primarystorage;

import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode;
import io.camunda.configuration.data.primarystorage.disk.FreeSpace;
import io.camunda.configuration.data.primarystorage.disk.HealthProbe;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

public class Disk {

  private static final String PREFIX = "camunda.data.primary-storage.disk";

  private static final Set<String> LEGACY_ENABLE_MONITORING_PROPERTIES =
      Set.of("zeebe.broker.data.disk.enableMonitoring");
  private static final Set<String> LEGACY_MONITORING_INTERVAL_PROPERTIES =
      Set.of("zeebe.broker.data.disk.monitoringInterval");

  /**
   * Configure disk monitoring to prevent getting into a non-recoverable state due to out of disk
   * space. When monitoring is enabled, the broker rejects commands and pause replication when the
   * required freeSpace is not available.
   */
  private boolean monitoringEnabled = true;

  /** Sets the interval at which the disk usage is monitored */
  private Duration monitoringInterval = Duration.ofSeconds(1);

  @NestedConfigurationProperty private FreeSpace freeSpace = new FreeSpace();

  /**
   * Disk health probe fsyncs and journal flushes that take longer than this are logged as slow. A
   * probe still running after this time is reported on every probe interval until it completes.
   * Must be at least 1ms.
   */
  private Duration slowFlushThreshold = Duration.ofSeconds(1);

  @NestedConfigurationProperty private HealthProbe healthProbe = new HealthProbe();

  public FreeSpace getFreeSpace() {
    return freeSpace;
  }

  public void setFreeSpace(final FreeSpace freeSpace) {
    this.freeSpace = freeSpace;
  }

  public Duration getSlowFlushThreshold() {
    return slowFlushThreshold;
  }

  public void setSlowFlushThreshold(final Duration slowFlushThreshold) {
    this.slowFlushThreshold = slowFlushThreshold;
  }

  public HealthProbe getHealthProbe() {
    return healthProbe;
  }

  public void setHealthProbe(final HealthProbe healthProbe) {
    this.healthProbe = healthProbe;
  }

  public boolean isMonitoringEnabled() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".monitoring-enabled",
        monitoringEnabled,
        Boolean.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_ENABLE_MONITORING_PROPERTIES);
  }

  public void setMonitoringEnabled(final boolean monitoringEnabled) {
    this.monitoringEnabled = monitoringEnabled;
  }

  public Duration getMonitoringInterval() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".monitoring-interval",
        monitoringInterval,
        Duration.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_MONITORING_INTERVAL_PROPERTIES);
  }

  public void setMonitoringInterval(final Duration monitoringInterval) {
    this.monitoringInterval = monitoringInterval;
  }
}
