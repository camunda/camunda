/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ClientStatusException;
import io.camunda.client.api.command.ProblemException;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.qa.util.topology.ClusterActuatorAssert;
import io.grpc.Status.Code;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Commands without a fixed partition are dispatched round-robin over the partitions that have a
 * leader. While a tenant recovers none has, and the caller must learn about the recovery rather
 * than see the back pressure error.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class RecoveryModeClientErrorIT {

  private static final String PROCESS_ID = "recovery-mode-client-error";
  private static final String RECOVERY_ERROR = "is currently in recovery mode";

  @TestZeebe(purgeAfterEach = false)
  private static TestCluster cluster =
      TestCluster.builder()
          .withEmbeddedGateway(true)
          .withBrokersCount(1)
          .withPartitionsCount(2)
          .withReplicationFactor(1)
          .build();

  @AutoClose private static CamundaClient restClient;
  @AutoClose private static CamundaClient grpcClient;

  @BeforeAll
  static void enterRecovery() {
    restClient = cluster.newClientBuilder().preferRestOverGrpc(true).build();
    grpcClient = cluster.newClientBuilder().preferRestOverGrpc(false).build();
    restClient
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(PROCESS_ID).startEvent().endEvent().done(), "process.bpmn")
        .send()
        .join();

    final var actuator = ClusterActuator.of(cluster.availableGateway());
    final var changeId = InProcessRestoreTestUtil.changeMode(restClient, "RECOVERING", false);
    Awaitility.await("the cluster transitions to RECOVERING")
        .timeout(Duration.ofMinutes(2))
        .untilAsserted(
            () ->
                ClusterActuatorAssert.assertThat(actuator)
                    .hasCompletedChanges(changeId)
                    .doesNotHavePendingChanges());
  }

  @Test
  void shouldReportRecoveryWhenCreatingInstanceOverRest() {
    Awaitility.await("the gateway sees every partition recovering")
        .timeout(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThatThrownBy(() -> createInstance(restClient))
                    .isInstanceOfSatisfying(
                        ProblemException.class,
                        problem -> {
                          assertThat(problem.details().getStatus()).isEqualTo(503);
                          assertThat(problem.details().getTitle()).isEqualTo("UNAVAILABLE");
                          assertThat(problem.details().getDetail()).contains(RECOVERY_ERROR);
                        }));
  }

  @Test
  void shouldReportRecoveryWhenCreatingInstanceOverGrpc() {
    Awaitility.await("the gateway sees every partition recovering")
        .timeout(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThatThrownBy(() -> createInstance(grpcClient))
                    .isInstanceOfSatisfying(
                        ClientStatusException.class,
                        error -> {
                          assertThat(error.getStatusCode()).isEqualTo(Code.UNAVAILABLE);
                          assertThat(error.getMessage()).contains(RECOVERY_ERROR);
                        }));
  }

  private static void createInstance(final CamundaClient client) {
    client.newCreateInstanceCommand().bpmnProcessId(PROCESS_ID).latestVersion().send().join();
  }
}
