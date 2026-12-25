/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.system.CpuAllocation;
import io.camunda.configuration.system.CpuAllocation.CpuAllocationMode;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;

/**
 * Broker-only startup validation for {@code camunda.system.cpu-allocation} and per-tenant CPU
 * shares. Invoked from broker system context assembly so standalone gateways and restore runs are
 * not constrained by broker actor-pool settings.
 */
@NullMarked
public final class CpuAllocationValidation {

  private static final String MODE_PROPERTY = "camunda.system.cpu-allocation.mode";
  private static final String SAMPLE_PERIOD_PROPERTY =
      "camunda.system.cpu-allocation.sample-period";
  private static final String MINIMUM_SHARE_PROPERTY =
      "camunda.system.cpu-allocation.minimum-share";
  private static final String ROOT_SHARE_PROPERTY = "camunda.system.cpu-allocation.share";
  private static final String TENANT_SHARE_PROPERTY =
      "camunda.physical-tenants.<id>.system.cpu-allocation.share";
  private static final String ACTOR_POOL_ENABLED_PROPERTY = "camunda.system.actor-pool.enabled";

  private CpuAllocationValidation() {}

  public static void validate(
      final CpuAllocation rootAllocation,
      final boolean tenantPoolsEnabled,
      final Map<String, Camunda> resolvedByTenant) {
    final CpuAllocationMode mode = rootAllocation.getMode();
    if (mode == CpuAllocationMode.NONE) {
      return;
    }

    final double reserved = rootAllocation.getReservedFraction();
    if (!Double.isFinite(reserved) || reserved < 0 || reserved >= 1) {
      throw new UnifiedConfigurationException(
          "camunda.system.cpu-allocation.reserved-fraction must be in [0, 1), but was " + reserved);
    }

    if (!tenantPoolsEnabled) {
      throw new UnifiedConfigurationException(
          String.format(
              Locale.ROOT,
              "%s is set to '%s', which requires %s=true. With one shared actor scheduler, a "
                  + "tenant's threads are not isolated in a per-tenant ThreadGroup, so a CPU "
                  + "budget cannot be charged.",
              MODE_PROPERTY,
              mode.name().toLowerCase(Locale.ROOT),
              ACTOR_POOL_ENABLED_PROPERTY));
    }

    final Duration samplePeriod = rootAllocation.getSamplePeriod();
    if (samplePeriod.isZero() || samplePeriod.isNegative()) {
      throw new UnifiedConfigurationException(
          String.format(
              Locale.ROOT,
              "%s must be a positive duration, but was %s.",
              SAMPLE_PERIOD_PROPERTY,
              samplePeriod));
    }

    final double minimumShare = rootAllocation.getMinimumShare();
    if (!Double.isFinite(minimumShare) || minimumShare <= 0) {
      throw new UnifiedConfigurationException(
          String.format(
              Locale.ROOT,
              "%s must be a finite positive number, but was %s.",
              MINIMUM_SHARE_PROPERTY,
              minimumShare));
    }

    final List<String> missingShareTenants =
        resolvedByTenant.entrySet().stream()
            .filter(entry -> entry.getValue().getSystem().getCpuAllocation().getShare() == null)
            .map(Map.Entry::getKey)
            .sorted()
            .toList();
    if (!missingShareTenants.isEmpty()) {
      throw new UnifiedConfigurationException(
          String.format(
              Locale.ROOT,
              "%s is set to '%s', so every physical tenant must resolve a CPU share, but the "
                  + "following tenants have none: %s. Configure %s for each tenant or set a "
                  + "default via %s.",
              MODE_PROPERTY,
              mode.name().toLowerCase(Locale.ROOT),
              String.join(", ", missingShareTenants),
              TENANT_SHARE_PROPERTY,
              ROOT_SHARE_PROPERTY));
    }

    final String nonPositiveShares =
        resolvedByTenant.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .filter(
                entry -> {
                  final Double share = entry.getValue().getSystem().getCpuAllocation().getShare();
                  return share == null || !Double.isFinite(share) || share <= 0;
                })
            .map(
                entry ->
                    entry.getKey()
                        + "="
                        + entry.getValue().getSystem().getCpuAllocation().getShare())
            .collect(Collectors.joining(", "));
    if (!nonPositiveShares.isEmpty()) {
      throw new UnifiedConfigurationException(
          String.format(
              Locale.ROOT,
              "Physical tenant CPU share must be a finite positive number, but found invalid "
                  + "values: %s.",
              nonPositiveShares));
    }

    final String belowMinimumShares =
        resolvedByTenant.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .filter(
                entry -> {
                  final Double share = entry.getValue().getSystem().getCpuAllocation().getShare();
                  return share != null && share < minimumShare;
                })
            .map(
                entry ->
                    entry.getKey()
                        + "="
                        + entry.getValue().getSystem().getCpuAllocation().getShare())
            .collect(Collectors.joining(", "));
    if (!belowMinimumShares.isEmpty()) {
      throw new UnifiedConfigurationException(
          String.format(
              Locale.ROOT,
              "Physical tenant CPU share must be at least %s (%s), but found lower values: %s.",
              MINIMUM_SHARE_PROPERTY,
              minimumShare,
              belowMinimumShares));
    }
  }
}
