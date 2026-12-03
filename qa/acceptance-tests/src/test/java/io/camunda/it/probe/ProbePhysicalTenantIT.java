/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.probe;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProbeResult;
import io.camunda.client.api.worker.probe.ActivatedProbe;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.client.api.worker.probe.ProbeHandler;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper;
import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.agrona.CloseHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A probe goes only to the workers of its physical tenant (AT14): the gateway sends a poll only to
 * the partitions of the poller's physical tenant, and a partition announces a probe only to the
 * polls of its own physical tenant.
 */
@ZeebeIntegration
final class ProbePhysicalTenantIT {

  private static final String TENANT_A = "tenanta";
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

  private static final PhysicalTenantsITHelper TENANTS =
      PhysicalTenantsITHelper.builder()
          .withTenant(PhysicalTenantsITHelper.DEFAULT_TENANT_ID, Storage.none())
          .withTenant(TENANT_A, Storage.none())
          .build();

  @TestZeebe(autoStart = false, purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      TENANTS.configure(new TestStandaloneBroker().withUnauthenticatedAccess());

  private static CamundaClient defaultClient;
  private static CamundaClient tenantAClient;

  @BeforeAll
  static void start() {
    BROKER.start();
    TENANTS.awaitTopologyComplete(BROKER, TENANT_A, 1, 1, 1);
    defaultClient =
        TENANTS
            .newClientBuilder(BROKER, PhysicalTenantsITHelper.DEFAULT_TENANT_ID)
            .preferRestOverGrpc(true)
            .build();
    tenantAClient = TENANTS.newClientBuilder(BROKER, TENANT_A).preferRestOverGrpc(true).build();
  }

  @AfterAll
  static void close() {
    CloseHelper.quietCloseAll(defaultClient, tenantAClient);
  }

  @Test
  void shouldSendAProbeOnlyToTheWorkersOfItsPhysicalTenant() {
    // given - a worker in each physical tenant, both for the same probe ID
    final String probeId = "validate-configuration/probe-pt:" + UUID.randomUUID();
    final List<ActivatedProbe> collectedInDefault = new CopyOnWriteArrayList<>();
    final List<ActivatedProbe> collectedInTenantA = new CopyOnWriteArrayList<>();
    try (final var defaultWorker =
            defaultClient
                .newProbeWorker()
                .probeId(probeId, answerAs("default-worker", collectedInDefault))
                .name("default-worker")
                .open();
        final var tenantAWorker =
            tenantAClient
                .newProbeWorker()
                .probeId(probeId, answerAs("tenanta-worker", collectedInTenantA))
                .name("tenanta-worker")
                .open()) {

      // when
      final ProbeResult tenantAResult = createProbe(tenantAClient, probeId);
      final ProbeResult defaultResult = createProbe(defaultClient, probeId);

      // then each probe was answered by the worker of its own physical tenant
      assertThat(tenantAResult.getWorker()).isEqualTo("tenanta-worker");
      assertThat(defaultResult.getWorker()).isEqualTo("default-worker");
      assertThat(collectedInTenantA)
          .singleElement()
          .extracting(ActivatedProbe::getPhysicalTenantId)
          .isEqualTo(TENANT_A);
      assertThat(collectedInDefault)
          .singleElement()
          .extracting(ActivatedProbe::getPhysicalTenantId)
          .isEqualTo(PhysicalTenantsITHelper.DEFAULT_TENANT_ID);
    }
  }

  private static ProbeHandler answerAs(final String worker, final List<ActivatedProbe> collected) {
    return probe -> {
      collected.add(probe);
      return ProbeAnswer.ok(Map.of("answeredBy", worker));
    };
  }

  private static ProbeResult createProbe(final CamundaClient client, final String probeId) {
    return client
        .newCreateProbeCommand()
        .probeId(probeId)
        .input("={region: \"eu-west-1\"}")
        .requestTimeout(REQUEST_TIMEOUT)
        .send()
        .join();
  }
}
