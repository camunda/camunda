/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.system.CpuAllocation;
import io.camunda.configuration.system.CpuAllocation.CpuAllocationMode;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CpuAllocationValidationTest {

  private static CpuAllocation rootAllocation(
      final CpuAllocationMode mode, final double minimumShare, final Double share) {
    final CpuAllocation allocation = new CpuAllocation();
    allocation.setMode(mode);
    allocation.setMinimumShare(minimumShare);
    allocation.setShare(share);
    return allocation;
  }

  private static Camunda tenantWithShare(final Double share) {
    final Camunda camunda = new Camunda();
    camunda.getSystem().getCpuAllocation().setShare(share);
    return camunda;
  }

  @ParameterizedTest
  @ValueSource(doubles = {-0.01, 1, 1.1, Double.NaN, Double.POSITIVE_INFINITY})
  void shouldRejectInvalidReservedFraction(final double reserved) {
    final var root = rootAllocation(CpuAllocationMode.FIXED, 0.1, 1.0);
    root.setReservedFraction(reserved);
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, Map.of()))
        .withMessageContaining("camunda.system.cpu-allocation.reserved-fraction");
  }

  @Test
  void shouldIgnoreCpuAllocationSettingsWhenModeIsNone() {
    // given mode=none with pools off, invalid reserved fraction, non-positive minimum share,
    // missing share, non-positive share, and share below minimum
    final CpuAllocation root = rootAllocation(CpuAllocationMode.NONE, -1.0, null);
    root.setReservedFraction(1.5);
    root.setSamplePeriod(Duration.ZERO);
    final Map<String, Camunda> tenants =
        Map.of(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            tenantWithShare(null),
            "tenanta",
            tenantWithShare(-0.5),
            "tenantb",
            tenantWithShare(0.01));

    // when / then validation is completely skipped
    assertThatCode(() -> CpuAllocationValidation.validate(root, false, tenants))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldDefaultToSamplingEvery100Milliseconds() {
    assertThat(new CpuAllocation().getSamplePeriod()).isEqualTo(Duration.ofMillis(100));
  }

  @ParameterizedTest
  @ValueSource(strings = {"PT0S", "PT-0.1S"})
  void shouldRejectAnInvalidSamplePeriod(final String period) {
    final var root = rootAllocation(CpuAllocationMode.FIXED, 0.1, 1.0);
    root.setSamplePeriod(Duration.parse(period));

    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, Map.of()))
        .withMessageContaining("camunda.system.cpu-allocation.sample-period");
  }

  @Test
  void shouldRejectFixedModeWhenTenantActorPoolsAreDisabled() {
    // given mode=fixed with actor pools disabled
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.1, 1.0);
    final Map<String, Camunda> tenants =
        Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, tenantWithShare(1.0));

    // when / then fails naming both properties and explaining the ThreadGroup requirement
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, false, tenants))
        .withMessageContaining("camunda.system.cpu-allocation.mode")
        .withMessageContaining("camunda.system.actor-pool.enabled")
        .withMessageContaining("ThreadGroup");
  }

  @ParameterizedTest
  @ValueSource(
      doubles = {0.0, -0.1, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
  void shouldRejectInvalidMinimumShare(final double invalidMinimumShare) {
    // given mode=fixed, pools enabled, and a non-finite or non-positive minimum share
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, invalidMinimumShare, 1.0);
    final Map<String, Camunda> tenants =
        Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, tenantWithShare(1.0));

    // when / then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, tenants))
        .withMessageContaining("camunda.system.cpu-allocation.minimum-share")
        .withMessageContaining(String.valueOf(invalidMinimumShare));
  }

  @Test
  void shouldAcceptWhenEveryTenantHasValidShareViaRootDefaultOrPerTenant() {
    // given mode=fixed, pools enabled, and valid shares across default and named tenants
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.1, 0.5);
    final Map<String, Camunda> tenants =
        Map.of(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            tenantWithShare(0.5),
            "tenanta",
            tenantWithShare(1.0),
            "tenantb",
            tenantWithShare(0.1));

    // when / then
    assertThatCode(() -> CpuAllocationValidation.validate(root, true, tenants))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldAcceptSingleDefaultTenantWithValidShare() {
    // given only the default tenant with a valid share
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.1, 1.0);
    final Map<String, Camunda> tenants =
        Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, tenantWithShare(1.0));

    // when / then
    assertThatCode(() -> CpuAllocationValidation.validate(root, true, tenants))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldRejectSingleDefaultTenantWithoutShare() {
    // given only the default tenant with no share
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.1, null);
    final Map<String, Camunda> tenants =
        Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, tenantWithShare(null));

    // when / then fails naming default and both share properties
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, tenants))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("camunda.physical-tenants.<id>.system.cpu-allocation.share")
        .withMessageContaining("camunda.system.cpu-allocation.share");
  }

  @Test
  void shouldRejectWhenOneOrMoreTenantsHaveNoShare() {
    // given multiple tenants, two of which have no share
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.1, null);
    final Map<String, Camunda> tenants =
        Map.of(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            tenantWithShare(1.0),
            "tenanta",
            tenantWithShare(null),
            "tenantb",
            tenantWithShare(null),
            "tenantc",
            tenantWithShare(0.5));

    // when / then lists all offending tenant ids and both share properties
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, tenants))
        .withMessageContaining("tenanta, tenantb")
        .withMessageNotContaining("tenantc")
        .withMessageContaining("camunda.physical-tenants.<id>.system.cpu-allocation.share")
        .withMessageContaining("camunda.system.cpu-allocation.share");
  }

  @ParameterizedTest
  @ValueSource(
      doubles = {0.0, -0.5, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
  void shouldRejectNonPositiveOrNonFiniteTenantShare(final double invalidShare) {
    // given a tenant with an invalid share value
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.1, null);
    final Map<String, Camunda> tenants =
        Map.of(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            tenantWithShare(1.0),
            "tenanta",
            tenantWithShare(invalidShare));

    // when / then lists the offending tenant and its value
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, tenants))
        .withMessageContaining("tenanta")
        .withMessageContaining(String.valueOf(invalidShare));
  }

  @Test
  void shouldRejectTenantShareBelowMinimumShare() {
    // given a tenant whose share is positive but below minimum-share
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.25, null);
    final Map<String, Camunda> tenants =
        Map.of(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            tenantWithShare(1.0),
            "tenanta",
            tenantWithShare(0.1));

    // when / then quotes both the tenant's share and minimum-share
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> CpuAllocationValidation.validate(root, true, tenants))
        .withMessageContaining("tenanta")
        .withMessageContaining("0.1")
        .withMessageContaining("camunda.system.cpu-allocation.minimum-share")
        .withMessageContaining("0.25");
  }

  @Test
  void shouldAcceptTenantShareEqualToMinimumShare() {
    // given a tenant whose share equals minimum-share exactly
    final CpuAllocation root = rootAllocation(CpuAllocationMode.FIXED, 0.25, null);
    final Map<String, Camunda> tenants =
        Map.of(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            tenantWithShare(1.0),
            "tenanta",
            tenantWithShare(0.25));

    // when / then exact equality is valid
    assertThatCode(() -> CpuAllocationValidation.validate(root, true, tenants))
        .doesNotThrowAnyException();
  }
}
