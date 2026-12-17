/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.system;

import java.time.Duration;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public class CpuAllocation {

  /**
   * Controls whether the broker enforces physical tenant CPU budgets. With {@code none} (the
   * default), the broker ignores shares and its behaviour is unchanged. With {@code fixed}, startup
   * requires {@code camunda.system.actor-pool.enabled=true} and a valid {@code share} for every
   * physical tenant. This setting does not change actor pool sizing.
   *
   * <p>This setting is cluster-wide (not overridable per physical tenant) and static: each broker
   * reads it on startup, changes require a rolling restart, and all brokers must use matching
   * values (brief skew during a rolling restart is tolerated). Experimental.
   */
  private CpuAllocationMode mode = CpuAllocationMode.NONE;

  /**
   * The lowest allowed {@code share} for any physical tenant, expressed in CPU per partition
   * replica (not per tenant and not per broker). Must be a finite positive number when {@code mode}
   * is not {@code none}.
   *
   * <p>This setting is cluster-wide (not overridable per physical tenant) and static: each broker
   * reads it on startup, changes require a rolling restart, and all brokers must use matching
   * values (brief skew during a rolling restart is tolerated). Ignored when {@code mode} is {@code
   * none}. Experimental.
   */
  private double minimumShare = 0.1;

  /**
   * The configured CPU share of a physical tenant, expressed in CPU per partition replica (not per
   * tenant and not per broker). Set at the root ({@code camunda.system.cpu-allocation.share}), this
   * acts as an explicit default inherited by every physical tenant (including {@code default}) that
   * does not declare its own {@code
   * camunda.physical-tenants.[tenant-id].system.cpu-allocation.share}.
   *
   * <p>Defaults to {@code null} (no implicit share): when {@code mode} is not {@code none}, every
   * physical tenant must resolve a finite share greater than or equal to {@code minimum-share},
   * either via the root default or via a per-tenant override, or the broker refuses to start.
   *
   * <p>This setting is static: each broker reads it on startup, changes require a rolling restart,
   * and all brokers must use matching values (brief skew during a rolling restart is tolerated).
   * Ignored when {@code mode} is {@code none}. Experimental.
   */
  private @Nullable Double share;

  /**
   * How often the broker checks CPU debt. Each sample still budgets the actual elapsed time times
   * the quota. Root-only and ignored when {@code mode} is {@code none}. Experimental.
   */
  private Duration samplePeriod = Duration.ofMillis(100);

  /**
   * Planning allowance, as a fraction of the broker's CPUs (0.15 = 15%), for work such as GC, Raft
   * and messaging. Usable capacity = effective CPU capacity × (1 − reserved-fraction), where the
   * effective capacity is the JVM's available processors capped by a readable container CPU quota.
   * The broker uses usable capacity only as the threshold for the overcommit metric and warning; it
   * does not reserve or cap this fraction, so tenant shares can still use it. Ignored when {@code
   * mode} is {@code none}. Experimental.
   */
  private double reservedFraction = 0;

  public double getReservedFraction() {
    return reservedFraction;
  }

  public void setReservedFraction(final double reservedFraction) {
    this.reservedFraction = reservedFraction;
  }

  public Duration getSamplePeriod() {
    return samplePeriod;
  }

  public void setSamplePeriod(final Duration samplePeriod) {
    this.samplePeriod = samplePeriod;
  }

  public CpuAllocationMode getMode() {
    return mode;
  }

  public void setMode(final CpuAllocationMode mode) {
    this.mode = mode;
  }

  public double getMinimumShare() {
    return minimumShare;
  }

  public void setMinimumShare(final double minimumShare) {
    this.minimumShare = minimumShare;
  }

  public @Nullable Double getShare() {
    return share;
  }

  public void setShare(final @Nullable Double share) {
    this.share = share;
  }

  public enum CpuAllocationMode {
    NONE,
    FIXED
  }
}
