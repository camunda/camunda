/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Configuration of the failover and failback of a data zone in a 2.5-region cluster. The region
 * controller runs only when it is enabled.
 */
@NullMarked
public final class FailoverCfg implements ConfigurationEntry {

  /**
   * The margin by which the detection window must exceed the time SWIM needs to mark a broker dead.
   */
  static final Duration DEAD_TIME_MARGIN = Duration.ofSeconds(10);

  private boolean enabled = false;
  private boolean automaticFailoverEnabled = true;
  private boolean automaticFailbackEnabled = true;
  private Duration detectionWindow = Duration.ofMinutes(1);
  private Duration recoveryTimeWindow = Duration.ofMinutes(1);
  private Duration cooldown = Duration.ofMinutes(5);

  /**
   * Refuses a configuration the failover cannot work with, as a failover on a wrongly shaped
   * cluster would remove the wrong replicas. Nothing is checked while the controller is off.
   */
  @Override
  public void init(final BrokerCfg globalConfig, final String brokerBase) {
    if (!enabled) {
      return;
    }

    requireNotNegative("detection-window", detectionWindow);
    requireNotNegative("recovery-time-window", recoveryTimeWindow);
    requireNotNegative("cooldown", cooldown);

    final var cluster = globalConfig.getCluster();
    if (!cluster.getSystemPartition().isEnabled()) {
      throw refusal("needs camunda.cluster.system-partition.enabled");
    }

    final var partitioning = globalConfig.getExperimental().getPartitioning();
    if (partitioning.getScheme() != Scheme.ZONE_AWARE) {
      throw refusal("needs camunda.cluster.partitioning.scheme zone-aware");
    }
    final var zones = partitioning.getZoneAware().zones();
    if (!isTwoDataZonesAndOneControlBroker(zones)) {
      throw refusal(
          "needs two data zones and a control zone with exactly one broker in"
              + " camunda.cluster.partitioning.zone-aware.zones, but has "
              + zones.stream()
                  .map(
                      zone ->
                          "%s (%s, %d brokers)"
                              .formatted(zone.name(), zone.role(), zone.numberOfBrokers()))
                  .toList());
    }

    final var membership = cluster.getMembership();
    final var deadTime =
        membership
            .getProbeInterval()
            .plus(membership.getProbeTimeout().multipliedBy(3))
            .plus(membership.getFailureTimeout());
    if (detectionWindow.compareTo(deadTime.plus(DEAD_TIME_MARGIN)) <= 0) {
      throw refusal(
          ("needs camunda.cluster.failover.detection-window (%s) above the %s SWIM needs to mark"
                  + " a broker dead plus %s")
              .formatted(detectionWindow, deadTime, DEAD_TIME_MARGIN));
    }
  }

  private static boolean isTwoDataZonesAndOneControlBroker(final List<ZoneCfg> zones) {
    final var control = zones.stream().filter(ZoneCfg::isControl).toList();
    return zones.size() == 3 && control.size() == 1 && control.get(0).numberOfBrokers() == 1;
  }

  private static void requireNotNegative(final String property, final Duration value) {
    if (value.isNegative()) {
      throw new IllegalArgumentException(
          "camunda.cluster.failover.%s must not be negative, but was %s."
              .formatted(property, value));
    }
  }

  private static IllegalArgumentException refusal(final String reason) {
    return new IllegalArgumentException("camunda.cluster.failover.enabled " + reason + ".");
  }

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(final boolean enabled) {
    this.enabled = enabled;
  }

  public boolean isAutomaticFailoverEnabled() {
    return automaticFailoverEnabled;
  }

  public void setAutomaticFailoverEnabled(final boolean automaticFailoverEnabled) {
    this.automaticFailoverEnabled = automaticFailoverEnabled;
  }

  public boolean isAutomaticFailbackEnabled() {
    return automaticFailbackEnabled;
  }

  public void setAutomaticFailbackEnabled(final boolean automaticFailbackEnabled) {
    this.automaticFailbackEnabled = automaticFailbackEnabled;
  }

  public Duration getDetectionWindow() {
    return detectionWindow;
  }

  public void setDetectionWindow(final Duration detectionWindow) {
    this.detectionWindow = detectionWindow;
  }

  public Duration getRecoveryTimeWindow() {
    return recoveryTimeWindow;
  }

  public void setRecoveryTimeWindow(final Duration recoveryTimeWindow) {
    this.recoveryTimeWindow = recoveryTimeWindow;
  }

  public Duration getCooldown() {
    return cooldown;
  }

  public void setCooldown(final Duration cooldown) {
    this.cooldown = cooldown;
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        enabled,
        automaticFailoverEnabled,
        automaticFailbackEnabled,
        detectionWindow,
        recoveryTimeWindow,
        cooldown);
  }

  @Override
  public boolean equals(final @Nullable Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final FailoverCfg that = (FailoverCfg) o;
    return enabled == that.enabled
        && automaticFailoverEnabled == that.automaticFailoverEnabled
        && automaticFailbackEnabled == that.automaticFailbackEnabled
        && Objects.equals(detectionWindow, that.detectionWindow)
        && Objects.equals(recoveryTimeWindow, that.recoveryTimeWindow)
        && Objects.equals(cooldown, that.cooldown);
  }

  @Override
  public String toString() {
    return "FailoverCfg{"
        + "enabled="
        + enabled
        + ", automaticFailoverEnabled="
        + automaticFailoverEnabled
        + ", automaticFailbackEnabled="
        + automaticFailbackEnabled
        + ", detectionWindow="
        + detectionWindow
        + ", recoveryTimeWindow="
        + recoveryTimeWindow
        + ", cooldown="
        + cooldown
        + '}';
  }
}
