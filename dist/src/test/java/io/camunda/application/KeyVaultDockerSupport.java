/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.search.response.Incident;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.HttpWaitStrategy;

/** What the Key Vault Docker tests share: the Camunda container, the client and the job steps. */
@NullMarked
final class KeyVaultDockerSupport {

  static final String REFERENCE_PREFIX = "camunda.secrets.";
  static final Duration AWAIT_TIMEOUT = Duration.ofMinutes(1);

  private static final Duration LONG_POLL_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration SHORT_POLL_TIMEOUT = Duration.ofSeconds(1);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private KeyVaultDockerSupport() {}

  /**
   * The Camunda image on {@code network}, with an unprotected API and {@code config} as its Spring
   * configuration. It is not yet configured for Lowkey; see {@link
   * LowkeyVaultContainer#configure(GenericContainer)}.
   */
  static GenericContainer<?> newCamundaContainer(
      final Network network, final Logger logger, final Map<String, Object> config)
      throws IOException {
    return new GenericContainer<>(AbstractCamundaDockerIT.CAMUNDA_TEST_DOCKER_IMAGE)
        .withLogConsumer(new Slf4jLogConsumer(logger))
        .withNetwork(network)
        .withNetworkAliases(AbstractCamundaDockerIT.CAMUNDA_NETWORK_ALIAS)
        .withExposedPorts(
            AbstractCamundaDockerIT.SERVER_PORT, AbstractCamundaDockerIT.MANAGEMENT_PORT)
        .waitingFor(
            new HttpWaitStrategy()
                .forPort(AbstractCamundaDockerIT.MANAGEMENT_PORT)
                .forPath("/actuator/health")
                .withReadTimeout(Duration.ofSeconds(120)))
        .withStartupTimeout(Duration.ofMinutes(5))
        .withEnv("CAMUNDA_DATA_PRIMARYSTORAGE_DISK_FREESPACE_PROCESSING", "512MB")
        .withEnv("CAMUNDA_DATA_PRIMARYSTORAGE_DISK_FREESPACE_REPLICATION", "200MB")
        .withEnv("CAMUNDA_SECURITY_AUTHENTICATION_UNPROTECTED_API", "true")
        .withEnv("CAMUNDA_SECURITY_AUTHORIZATIONS_ENABLED", "false")
        .withEnv("SPRING_APPLICATION_JSON", MAPPER.writeValueAsString(config));
  }

  /** A REST client for the started {@code camunda} container. */
  static CamundaClientBuilder newClientBuilder(final GenericContainer<?> camunda) {
    return CamundaClient.newClientBuilder()
        .preferRestOverGrpc(true)
        .restAddress(
            URI.create(
                "http://%s:%d"
                    .formatted(
                        camunda.getHost(),
                        camunda.getMappedPort(AbstractCamundaDockerIT.SERVER_PORT))))
        .defaultRequestTimeout(REQUEST_TIMEOUT);
  }

  /** A unique id, used as both process id and job type so that tests never see each other's. */
  static String uniqueJobType() {
    return "job" + UUID.randomUUID().toString().replace("-", "");
  }

  /** Deploys a process whose job gets the secret {@code secretName} as its {@code token}. */
  static void deployProcess(
      final CamundaClient client, final String processId, final String secretName) {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    task ->
                        task.zeebeJobType(processId)
                            .zeebeInputExpression(REFERENCE_PREFIX + secretName, "token"))
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
  }

  static long createInstance(
      final CamundaClient client, final String processId, final Map<String, Object> variables) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  static ActivatedJob activateOneJob(final CamundaClient client, final String jobType) {
    final var jobs =
        client
            .newActivateJobsCommand()
            .jobType(jobType)
            .maxJobsToActivate(1)
            .timeout(Duration.ofMinutes(5))
            .requestTimeout(LONG_POLL_TIMEOUT)
            .send()
            .join()
            .getJobs();
    assertThat(jobs).hasSize(1);
    return jobs.getFirst();
  }

  /**
   * Polls for {@code jobType}'s jobs, which is what makes the engine resolve their secret
   * references, until the process instance has an incident, and returns it.
   */
  static Incident awaitIncident(
      final CamundaClient client, final String jobType, final long processInstanceKey) {
    return Awaitility.await("an incident on process instance " + processInstanceKey)
        .atMost(AWAIT_TIMEOUT)
        .until(
            () -> {
              client
                  .newActivateJobsCommand()
                  .jobType(jobType)
                  .maxJobsToActivate(1)
                  .requestTimeout(SHORT_POLL_TIMEOUT)
                  .send()
                  .join();
              return client
                  .newIncidentSearchRequest()
                  .filter(f -> f.processInstanceKey(processInstanceKey))
                  .send()
                  .join()
                  .items();
            },
            (List<Incident> incidents) -> !incidents.isEmpty())
        .getFirst();
  }
}
