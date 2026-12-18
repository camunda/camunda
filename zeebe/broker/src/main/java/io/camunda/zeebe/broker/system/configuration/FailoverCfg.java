/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Configuration of the failover and failback of a data zone in a 2.5-region cluster. The region
 * controller runs only when it is enabled. The rest is read from the configuration of the system
 * partition leader and never stored in the cluster.
 */
@NullMarked
public final class FailoverCfg implements ConfigurationEntry {
  public static final Duration DEFAULT_DETECTION_WINDOW = Duration.ofMinutes(1);
  public static final Duration DEFAULT_RECOVERY_TIME_WINDOW = Duration.ofMinutes(1);
  public static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(5);

  private boolean enabled = false;
  private boolean automaticFailoverEnabled = true;
  private boolean automaticFailbackEnabled = true;
  private Duration detectionWindow = DEFAULT_DETECTION_WINDOW;
  private Duration recoveryTimeWindow = DEFAULT_RECOVERY_TIME_WINDOW;
  private Duration cooldown = DEFAULT_COOLDOWN;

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
