/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.management;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ActivateJobsResponse;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.intent.JobBatchIntent;
import io.camunda.zeebe.qa.util.actuator.JobActivationsActuator;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;

/**
 * The REST gateway can't always detect that a client closed its long-poll connection (e.g. behind
 * Docker's userland proxy). Such a request could activate a job that never reaches a worker, so
 * Camunda Process Test cancels the pending requests through this endpoint between test cases.
 */
@ZeebeIntegration
final class JobActivationsEndpointIT {

  private static final Duration LONG_POLL_TIMEOUT = Duration.ofMinutes(5);

  @TestZeebe
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withRecordingExporter(true)
          .withUnifiedConfig(cfg -> cfg.getApi().getLongPolling().setEnabled(true))
          .withProperty("management.endpoint.jobActivations.access", "unrestricted");

  @AutoClose private CamundaClient client;

  private final String jobType = Strings.newRandomValidBpmnId();

  @Test
  void shouldCancelPendingRestLongPollRequests() {
    // given
    client = newRestClient();
    final var pendingActivation = sendLongPollActivation(client);
    awaitActivationReachedBroker();

    // when
    final var response = JobActivationsActuator.of(broker).cancelAll();

    // then
    assertThat(response.cancelledRequests()).isOne();
    assertThat(pendingActivation)
        .failsWithin(Duration.ofSeconds(30))
        .withThrowableThat()
        .withMessageContaining(
            "Pending job activation requests have been cancelled through the management API");
  }

  @Test
  void shouldReturnNoCancelledRequestsIfNoneArePending() {
    // when
    final var response = JobActivationsActuator.of(broker).cancelAll();

    // then
    assertThat(response.cancelledRequests()).isZero();
  }

  @Test
  void shouldActivateJobForNewClientAfterCancellingRequestOfClosedClient() {
    // given - the job worker of a previous test case closed while its long-poll was pending
    try (final var closedClient = newRestClient()) {
      sendLongPollActivation(closedClient);
      awaitActivationReachedBroker();
    }
    JobActivationsActuator.of(broker).cancelAll();

    // when - the next test case creates a job of the same type
    client = newRestClient();
    createJob();
    final var activatedJobs =
        client
            .newActivateJobsCommand()
            .jobType(jobType)
            .maxJobsToActivate(1)
            .requestTimeout(Duration.ofSeconds(30))
            .send()
            .join(1, TimeUnit.MINUTES);

    // then
    assertThat(activatedJobs.getJobs()).hasSize(1);
  }

  private CamundaClient newRestClient() {
    return broker.newClientBuilder().preferRestOverGrpc(true).build();
  }

  private CompletableFuture<ActivateJobsResponse> sendLongPollActivation(
      final CamundaClient camundaClient) {
    return camundaClient
        .newActivateJobsCommand()
        .jobType(jobType)
        .maxJobsToActivate(1)
        .requestTimeout(LONG_POLL_TIMEOUT)
        .send()
        .toCompletableFuture();
  }

  private void awaitActivationReachedBroker() {
    assertThat(
            RecordingExporter.jobBatchRecords(JobBatchIntent.ACTIVATE).withType(jobType).exists())
        .isTrue();
  }

  private void createJob() {
    final var processId = Strings.newRandomValidBpmnId();
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
  }
}
