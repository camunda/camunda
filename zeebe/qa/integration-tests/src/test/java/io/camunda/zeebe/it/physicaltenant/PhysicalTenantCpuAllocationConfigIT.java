/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.client.CamundaClient;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.configuration.system.CpuAllocation.CpuAllocationMode;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies startup validation and static lifecycle of {@code camunda.system.cpu-allocation} and
 * per-tenant CPU shares on a real standalone broker.
 */
@Timeout(180)
final class PhysicalTenantCpuAllocationConfigIT {

  private static final String DEFAULT_TENANT = PhysicalTenantsITHelper.DEFAULT_TENANT_ID;
  private static final String TENANT_A = "tenanta";

  private static final PhysicalTenantsITHelper TENANTS =
      PhysicalTenantsITHelper.builder()
          .withTenant(DEFAULT_TENANT, Storage.none(), 1)
          .withTenant(TENANT_A, Storage.none(), 1)
          .build();

  @Test
  void shouldRefuseToStartWhenFixedModeIsSetWithActorPoolsDisabled() {
    // given - mode=fixed with actor pools disabled (default false)
    try (final var broker =
        newBroker()
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(false);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.FIXED);
                  camunda.getSystem().getCpuAllocation().setShare(1.0);
                })) {

      // when / then
      assertThatThrownBy(broker::start)
          .hasRootCauseInstanceOf(UnifiedConfigurationException.class)
          .hasStackTraceContaining("camunda.system.cpu-allocation.mode")
          .hasStackTraceContaining("camunda.system.actor-pool.enabled");
    }
  }

  @Test
  void shouldRefuseToStartWhenFixedModeIsSetAndTenantHasNoShare() {
    // given - mode=fixed, pools enabled, only default has a share while tenanta has none
    try (final var broker =
        newBroker()
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(true);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.FIXED);
                })
            .withPtConfig(
                DEFAULT_TENANT, camunda -> camunda.getSystem().getCpuAllocation().setShare(1.0))) {

      // when / then
      assertThatThrownBy(broker::start)
          .hasRootCauseInstanceOf(UnifiedConfigurationException.class)
          .hasStackTraceContaining(TENANT_A)
          .hasStackTraceContaining("camunda.system.cpu-allocation.share");
    }
  }

  @Test
  void shouldRefuseToStartWhenTenantShareIsBelowMinimumShare() {
    // given - mode=fixed, pools enabled, minimum-share=0.5, tenanta share=0.2
    try (final var broker =
        newBroker()
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(true);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.FIXED);
                  camunda.getSystem().getCpuAllocation().setMinimumShare(0.5);
                  camunda.getSystem().getCpuAllocation().setShare(1.0);
                })
            .withPtConfig(
                TENANT_A, camunda -> camunda.getSystem().getCpuAllocation().setShare(0.2))) {

      // when / then
      assertThatThrownBy(broker::start)
          .hasRootCauseInstanceOf(UnifiedConfigurationException.class)
          .hasStackTraceContaining(TENANT_A)
          .hasStackTraceContaining("camunda.system.cpu-allocation.minimum-share");
    }
  }

  @Test
  void shouldStartAndServeTrafficWhenFixedModeHasValidShares() {
    // given - mode=fixed, pools enabled, valid root default share and per-tenant override
    try (final var broker =
        newBroker()
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(true);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.FIXED);
                  camunda.getSystem().getCpuAllocation().setShare(1.0);
                })
            .withPtConfig(
                TENANT_A, camunda -> camunda.getSystem().getCpuAllocation().setShare(0.5))) {

      // when
      broker.start();

      // then - both default and tenanta serve traffic
      assertTrafficServedByBothTenants(broker);
      final var resolver = broker.bean(PhysicalTenantResolver.class);
      assertThat(
              resolver.forPhysicalTenant(DEFAULT_TENANT).getSystem().getCpuAllocation().getShare())
          .isEqualTo(1.0);
      assertThat(resolver.forPhysicalTenant(TENANT_A).getSystem().getCpuAllocation().getShare())
          .isEqualTo(0.5);
    }
  }

  @Test
  void shouldStartUnchangedWhenModeIsNoneEvenWithInvalidSharesAndPoolsDisabled() {
    // given - mode=none with pools off, invalid minimum-share, and invalid per-tenant share
    try (final var broker =
        newBroker()
            .withUnifiedConfig(
                camunda -> {
                  camunda.getSystem().getActorPool().setEnabled(false);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.NONE);
                  camunda.getSystem().getCpuAllocation().setMinimumShare(-1.0);
                })
            .withPtConfig(
                TENANT_A, camunda -> camunda.getSystem().getCpuAllocation().setShare(-0.5))) {

      // when
      broker.start();

      // then - broker starts and serves traffic with unchanged behaviour
      assertTrafficServedByBothTenants(broker);
    }
  }

  @Test
  void shouldPickUpChangedCpuAllocationOnRestartWithoutModifyingPersistedClusterConfiguration(
      @TempDir final Path workingDirectory, @TempDir final Path dataDirectory) throws IOException {
    // given - a running broker with mode=none and actor pools enabled
    final Path topologyFile = dataDirectory.resolve(".topology.meta");
    try (final var broker =
        newBroker()
            .withWorkingDirectory(workingDirectory)
            .withUnifiedConfig(
                camunda -> {
                  camunda.getData().getPrimaryStorage().setDirectory(dataDirectory.toString());
                  camunda.getSystem().getActorPool().setEnabled(true);
                  camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.NONE);
                })) {
      broker.start();
      assertTrafficServedByBothTenants(broker);
      assertThat(
              broker
                  .bean(UnifiedConfiguration.class)
                  .getCamunda()
                  .getSystem()
                  .getCpuAllocation()
                  .getMode())
          .isEqualTo(CpuAllocationMode.NONE);
      assertThat(topologyFile).isRegularFile();
      final byte[] topologyBeforeRestart = Files.readAllBytes(topologyFile);

      // when - stop, update mode and shares statically, and restart on the same data directory
      broker.stop();
      broker
          .withUnifiedConfig(
              camunda -> {
                camunda.getSystem().getCpuAllocation().setMode(CpuAllocationMode.FIXED);
                camunda.getSystem().getCpuAllocation().setShare(1.0);
              })
          .withPtConfig(TENANT_A, camunda -> camunda.getSystem().getCpuAllocation().setShare(0.5));
      broker.start();

      // then - broker picks up the new static settings, serves traffic, and persisted cluster
      // configuration is untouched
      assertTrafficServedByBothTenants(broker);
      assertThat(
              broker
                  .bean(UnifiedConfiguration.class)
                  .getCamunda()
                  .getSystem()
                  .getCpuAllocation()
                  .getMode())
          .isEqualTo(CpuAllocationMode.FIXED);
      final var resolver = broker.bean(PhysicalTenantResolver.class);
      assertThat(
              resolver.forPhysicalTenant(DEFAULT_TENANT).getSystem().getCpuAllocation().getShare())
          .isEqualTo(1.0);
      assertThat(resolver.forPhysicalTenant(TENANT_A).getSystem().getCpuAllocation().getShare())
          .isEqualTo(0.5);
      assertThat(Files.readAllBytes(topologyFile)).isEqualTo(topologyBeforeRestart);
    }
  }

  private static TestStandaloneBroker newBroker() {
    return TENANTS.configure(new TestStandaloneBroker().withUnauthenticatedAccess());
  }

  private static void assertTrafficServedByBothTenants(final TestStandaloneBroker broker) {
    try (final CamundaClient defaultClient =
            TENANTS.newClientBuilder(broker, DEFAULT_TENANT).build();
        final CamundaClient tenantAClient = TENANTS.newClientBuilder(broker, TENANT_A).build()) {
      awaitWritesAccepted(defaultClient);
      awaitWritesAccepted(tenantAClient);
    }
  }

  private static void awaitWritesAccepted(final CamundaClient client) {
    await("tenant accepts writes")
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThatCode(
                        () ->
                            client
                                .newPublishMessageCommand()
                                .messageName("cpu-allocation-config-msg")
                                .correlationKey(UUID.randomUUID().toString())
                                .requestTimeout(Duration.ofSeconds(5))
                                .send()
                                .join())
                    .doesNotThrowAnyException());
  }
}
