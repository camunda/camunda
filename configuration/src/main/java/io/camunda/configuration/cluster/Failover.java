/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.cluster;

import java.time.Duration;
import org.jspecify.annotations.NullMarked;

/**
 * Experimental: failover and failback of a data zone in a 2.5-region cluster, decided by the leader
 * of the system partition. Detection and status always run; these properties only steer the
 * automatic operations and their timing.
 */
@NullMarked
public class Failover {

  /**
   * Whether this broker runs the region controller, which detects the loss and recovery of a zone
   * and fails it over and back. This is a temporary feature flag: every broker of the cluster must
   * use the same value. It needs the system partition.
   */
  private boolean enabled = false;

  /** Whether the cluster fails a lost data zone over by itself. */
  private boolean automaticFailoverEnabled = true;

  /**
   * Whether the cluster fails a recovered data zone back by itself. Independent of
   * automaticFailoverEnabled.
   */
  private boolean automaticFailbackEnabled = true;

  /**
   * How long all brokers of a data zone have to be unreachable before the zone is declared lost,
   * and how long they have to be alive again before it is declared recovered. Must be greater than
   * the time the membership protocol needs to mark a broker dead.
   */
  private Duration detectionWindow = Duration.ofMinutes(1);

  /**
   * How long the cluster waits after a zone is declared lost or recovered before it commits the
   * failover or failback. Zero commits it at once.
   */
  private Duration recoveryTimeWindow = Duration.ofMinutes(1);

  /**
   * How long after a failover or failback no automatic failover or failback starts. A manual one is
   * not held by it.
   */
  private Duration cooldown = Duration.ofMinutes(5);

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
  public String toString() {
    return "Failover{"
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
