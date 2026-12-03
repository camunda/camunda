/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.client.CamundaClient;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.migration.VersionCompatibilityCheck;
import io.camunda.zeebe.util.migration.VersionCompatibilityCheck.CheckResult.Compatible;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 8.10 registers a physical tenant declared as {@code camunda.physical-tenants.tenant-a.*} under
 * the Spring-normalised id {@code tenanta}: its partition group, and so its data directory, is
 * named {@code tenanta}. 8.11 rejects {@code tenant-a} as written and asks to rename it to {@code
 * tenanta}. These tests prove that the rename keeps the tenant's data, and show what happens with
 * any other id or without the rename.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class PhysicalTenantIdUpgradeIT {

  private static final Logger LOG = LoggerFactory.getLogger(PhysicalTenantIdUpgradeIT.class);
  private static final String NORMALISED_ID = "tenanta";
  private static final String OTHER_ID = "tenantb";
  private static final String PROCESS_ID = "pt-upgrade-process";
  private static final String JOB_TYPE = "pt-upgrade-job";

  private final ContainerState state = new ContainerState();
  private long processInstanceKey;

  @BeforeEach
  void setUp() {
    final String previous = VersionUtil.getPreviousVersion();
    final String current = VersionUtil.getVersion().replace("-SNAPSHOT", "");
    Assumptions.assumeTrue(
        previous != null && previous.startsWith("8.10."),
        "Only 8.10 accepts and normalises a dashed physical tenant id, previous is " + previous);
    Assumptions.assumeTrue(
        VersionCompatibilityCheck.check(previous, current) instanceof Compatible,
        "Unsupported upgrade path " + previous + " → " + current);

    // given - 8.10 with the tenant declared as tenant-a, which it registers as tenanta
    state
        .withPartitionCount(1)
        .withOldBroker()
        .withOldBrokerEnv(
            "SPRING_APPLICATION_JSON",
            """
            {"camunda":{"physical-tenants":{"tenant-a":{\
            "security":{"authorizations":{"enabled":false}},\
            "data":{"secondary-storage":{"type":"none"}}}}}}""")
        .start(false);

    try (final CamundaClient client = state.newPhysicalTenantClient(NORMALISED_ID)) {
      Awaitility.await("tenanta is reachable on the previous version")
          .atMost(Duration.ofMinutes(1))
          .ignoreExceptions()
          .untilAsserted(() -> client.newTopologyRequest().send().join());
      deployProcess(client);
      processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(PROCESS_ID)
              .latestVersion()
              .send()
              .join()
              .getProcessInstanceKey();
    }
    state.close();
  }

  @AfterEach
  void tearDown() {
    state.close();
  }

  @Test
  void shouldKeepTenantDataWhenRenamedToNormalisedId() {
    // when - the current version starts with the tenant id as 8.10 registered it
    configureNewBrokerTenant(NORMALISED_ID);
    state.withNewBroker().start(false);

    // then - the tenant's job created on 8.10 is still there and can be completed
    try (final CamundaClient client = state.newPhysicalTenantClient(NORMALISED_ID)) {
      final var job =
          Awaitility.await("job created on 8.10 is activatable under tenanta")
              .atMost(Duration.ofMinutes(1))
              .ignoreExceptions()
              .until(
                  () ->
                      client
                          .newActivateJobsCommand()
                          .jobType(JOB_TYPE)
                          .maxJobsToActivate(1)
                          .send()
                          .join()
                          .getJobs(),
                  jobs -> !jobs.isEmpty())
              .getFirst();
      assertThat(job.getProcessInstanceKey()).isEqualTo(processInstanceKey);
      client.newCompleteCommand(job.getKey()).send().join();

      // and - the process deployed on 8.10 is still known to the tenant
      assertThat(
              client
                  .newCreateInstanceCommand()
                  .bpmnProcessId(PROCESS_ID)
                  .latestVersion()
                  .send()
                  .join()
                  .getProcessInstanceKey())
          .isPositive();
    }
  }

  @Test
  void shouldNotExposeTenantDataUnderDifferentId() {
    // when - the current version starts with a valid id other than the one 8.10 registered
    configureNewBrokerTenant(OTHER_ID);
    state.withNewBroker().start(false);

    // then - tenantb starts empty: the 8.10 process and job are not visible under it
    try (final CamundaClient client = state.newPhysicalTenantClient(OTHER_ID)) {
      Awaitility.await("tenantb is reachable")
          .atMost(Duration.ofMinutes(1))
          .ignoreExceptions()
          .untilAsserted(() -> client.newTopologyRequest().send().join());
      assertThat(
              client
                  .newActivateJobsCommand()
                  .jobType(JOB_TYPE)
                  .maxJobsToActivate(10)
                  .requestTimeout(Duration.ofSeconds(2))
                  .send()
                  .join()
                  .getJobs())
          .isEmpty();
      assertThatThrownBy(
              () ->
                  client
                      .newCreateInstanceCommand()
                      .bpmnProcessId(PROCESS_ID)
                      .latestVersion()
                      .send()
                      .join())
          .hasMessageContaining(PROCESS_ID);
    }

    // and - the 8.10 tenanta group stays in the persisted topology, marked disabled and without
    // partitions on the broker; its data is neither served nor deleted
    final var tenantATopology = ClusterActuator.of(state.springBroker()).getTopology(NORMALISED_ID);
    LOG.info("Topology of the undeclared tenanta after the upgrade: {}", tenantATopology);
    assertThat(tenantATopology.getPhysicalTenants())
        .singleElement()
        .satisfies(
            tenant -> {
              assertThat(tenant.getId()).isEqualTo(NORMALISED_ID);
              assertThat(tenant.getDisabled()).isTrue();
            });
    assertThat(tenantATopology.getBrokers())
        .allSatisfy(broker -> assertThat(broker.getPartitions()).isEmpty());
  }

  @Test
  void shouldRejectDashedIdAndNameNormalisedId() {
    // when - the current version starts with the tenant id exactly as written for 8.10
    configureNewBrokerTenant("tenant-a");

    // then - startup fails and the error asks to rename it to the id 8.10 registered
    assertThatThrownBy(() -> state.withNewBroker().start(false))
        .rootCause()
        .hasMessageContaining("Rename it to '" + NORMALISED_ID + "'");
  }

  private void configureNewBrokerTenant(final String tenantId) {
    final String prefix = "camunda.physical-tenants." + tenantId;
    state
        .withNewBrokerProperty(prefix + ".security.authorizations.enabled", false)
        .withNewBrokerProperty(prefix + ".data.secondary-storage.type", "none");
  }

  private static void deployProcess(final CamundaClient client) {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(PROCESS_ID)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
                .endEvent()
                .done(),
            PROCESS_ID + ".bpmn")
        .send()
        .join();
  }
}
