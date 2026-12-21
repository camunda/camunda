/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.engine.multitenancy;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.command.TopologyRequestStep1;
import io.camunda.client.api.command.enums.TenantFilter;
import io.camunda.client.api.response.ActivateJobsResponse;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.response.AssignUserTaskResponse;
import io.camunda.client.api.response.BroadcastSignalResponse;
import io.camunda.client.api.response.CompleteJobResponse;
import io.camunda.client.api.response.CompleteUserTaskResponse;
import io.camunda.client.api.response.CorrelateMessageResponse;
import io.camunda.client.api.response.DeleteResourceResponse;
import io.camunda.client.api.response.DeploymentEvent;
import io.camunda.client.api.response.EvaluateConditionalResponse;
import io.camunda.client.api.response.EvaluateDecisionResponse;
import io.camunda.client.api.response.MigrateProcessInstanceResponse;
import io.camunda.client.api.response.ModifyProcessInstanceResponse;
import io.camunda.client.api.response.Process;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.client.api.response.PublishMessageResponse;
import io.camunda.client.api.response.ResolveIncidentResponse;
import io.camunda.client.api.response.UnassignUserTaskResponse;
import io.camunda.client.api.response.UpdateTimeoutJobResponse;
import io.camunda.client.api.response.UpdateUserTaskResponse;
import io.camunda.client.impl.basicauth.BasicAuthCredentialsProviderBuilder;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.zeebe.it.util.AuthorizationsUtil;
import io.camunda.zeebe.it.util.ZeebeResourcesHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.apache.hc.core5.http.HttpStatus;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@ZeebeIntegration
public class MultiTenancyIT {

  @Container
  private static final ElasticsearchContainer CONTAINER =
      TestSearchContainers.createDefaultElasticsearchContainer();

  private static final String DEFAULT_TENANT = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
  private static final String TENANT_A = "tenantA";
  private static final String TENANT_B = "tenantB";
  private static final String USER_TENANT_A = "userTenantA";
  private static final String USER_TENANT_B = "userTenantB";
  private static final String USER_TENANT_A_AND_B = "userTenantAB";
  private static final String USER_TENANT_A_WITHOUT_DEFAULT_TENANT = "userTenantANoDefault";
  private static final String USER_WITHOUT_TENANT = "userNoTenant";

  @TestZeebe(autoStart = false, purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withRecordingExporter(true)
          .withBasicAuth()
          .withMultiTenancyEnabled()
          .withAuthenticatedAccess()
          .withSecondaryStorageType(SecondaryStorageType.elasticsearch)
          .withSecurityConfig(
              cfg ->
                  cfg.getInitialization()
                      .setUsers(
                          List.of(
                              new ConfiguredUser(
                                  USER_TENANT_A, USER_TENANT_A, USER_TENANT_A, "test@camunda.com"),
                              new ConfiguredUser(
                                  USER_TENANT_B, USER_TENANT_B, USER_TENANT_B, "test@camunda.com"),
                              new ConfiguredUser(
                                  USER_TENANT_A_AND_B,
                                  USER_TENANT_A_AND_B,
                                  USER_TENANT_A_AND_B,
                                  "test@camunda.com"))))
          .withSecurityConfig(
              cfg -> {
                final var defaultRoles = new HashMap<>(cfg.getInitialization().getDefaultRoles());
                defaultRoles.put(
                    "admin",
                    Map.of("users", List.of(USER_TENANT_A, USER_TENANT_B, USER_TENANT_A_AND_B)));
                cfg.getInitialization().setDefaultRoles(defaultRoles);
              });

  private String processId;
  private String migratedProcessId;
  private BpmnModelInstance process;
  private BpmnModelInstance migratedProcess;

  @BeforeAll
  static void init() {
    BROKER
        .withCamundaExporter("http://" + CONTAINER.getHttpHostAddress())
        .withUnifiedConfig(
            cfg ->
                cfg.getData()
                    .getSecondaryStorage()
                    .getElasticsearch()
                    .setUrl("http://" + CONTAINER.getHttpHostAddress()))
        .start();

    // We can do the setup with any user. We pick user A for convenience.
    try (final var client = createCamundaClient(USER_TENANT_A);
        final var authUtil =
            new AuthorizationsUtil(BROKER, client, CONTAINER.getHttpHostAddress())) {
      authUtil.awaitUserExistsInElasticsearch(USER_TENANT_A);
      authUtil.awaitUserExistsInElasticsearch(USER_TENANT_B);
      authUtil.awaitUserExistsInElasticsearch(USER_TENANT_A_AND_B);
      // These users need to be created manually. If they are part of the configured users they
      // would get the <default> tenant assigned.
      authUtil.createUser(
          USER_TENANT_A_WITHOUT_DEFAULT_TENANT, USER_TENANT_A_WITHOUT_DEFAULT_TENANT);
      authUtil.createUser(USER_WITHOUT_TENANT, USER_WITHOUT_TENANT);

      createTenantAndAssignUsers(
          client,
          TENANT_A,
          USER_TENANT_A,
          USER_TENANT_A_AND_B,
          USER_TENANT_A_WITHOUT_DEFAULT_TENANT);
      createTenantAndAssignUsers(client, TENANT_B, USER_TENANT_B, USER_TENANT_A_AND_B);
    }
  }

  @BeforeEach
  void setup() {
    RecordingExporter.reset();
    processId = Strings.newRandomValidBpmnId();
    process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", b -> b.zeebeJobType("type"))
            .endEvent()
            .done();

    migratedProcessId = Strings.newRandomValidBpmnId();
    migratedProcess =
        Bpmn.createExecutableProcess(migratedProcessId)
            .startEvent()
            .serviceTask("migrated-task", b -> b.zeebeJobType("type"))
            .endEvent()
            .done();
  }

  @ParameterizedTest
  @MethodSource("provideTopologyCases")
  void shouldAuthorizeTopologyRequestWithTenantAccess(
      final UnaryOperator<TopologyRequestStep1> apiPicker) {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // when
      final var topology = apiPicker.apply(client.newTopologyRequest()).send().join();

      // then
      assertThat(topology.getBrokers()).hasSize(1);
    }
  }

  @ParameterizedTest
  @MethodSource("provideTopologyCases")
  void shouldAuthorizeTopologyRequestWithoutTenantAccess(
      final UnaryOperator<TopologyRequestStep1> apiPicker) {
    try (final var client = createCamundaClient(USER_TENANT_A_WITHOUT_DEFAULT_TENANT)) {
      // when
      final var topology = apiPicker.apply(client.newTopologyRequest()).send().join();

      // then
      assertThat(topology.getBrokers()).hasSize(1);
    }
  }

  @Test
  void shouldAuthorizeDeployProcess() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // when
      final Future<DeploymentEvent> response =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(response)
          .describedAs("Expect that process can be deployed for tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldDenyDeployResourceWhenUnauthorized() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // when
      final Future<DeploymentEvent> result =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to perform operation 'CREATE' on resource 'RESOURCE' for tenant '%s', but user is not assigned to this tenant"
                  .formatted(TENANT_B, USER_TENANT_A));
    }
  }

  @Test
  void shouldDenyDeployResourceWhenUnauthorizedForDefaultTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A_WITHOUT_DEFAULT_TENANT)) {
      // when
      final Future<DeploymentEvent> result =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(DEFAULT_TENANT)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to perform operation 'CREATE' on resource 'RESOURCE' for tenant '%s', but user is not assigned to this tenant"
                  .formatted(
                      TenantOwned.DEFAULT_TENANT_IDENTIFIER, USER_TENANT_A_WITHOUT_DEFAULT_TENANT));
    }
  }

  @SuppressWarnings("deprecation")
  @Test
  void shouldDenyDeployProcessWhenUnauthorizedForDefaultTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A_WITHOUT_DEFAULT_TENANT)) {
      // when
      // note that deploy process command is always only for the default tenant
      final Future<DeploymentEvent> result =
          client.newDeployCommand().addProcessModel(process, "process.bpmn").send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("PERMISSION_DENIED")
          .withMessageContaining(
              "Expected to perform operation 'CREATE' on resource 'RESOURCE' for tenant '%s', but user is not assigned to this tenant"
                  .formatted(
                      TenantOwned.DEFAULT_TENANT_IDENTIFIER, USER_TENANT_A_WITHOUT_DEFAULT_TENANT));
    }
  }

  @Test
  void shouldAuthorizeDeleteResource() throws ExecutionException, InterruptedException {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      final Future<DeploymentEvent> deploymentResponse =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send();
      assertThat(deploymentResponse)
          .describedAs("Expect that process was deployed for tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
      final long resourceKey =
          deploymentResponse.get().getProcesses().get(0).getProcessDefinitionKey();

      // when
      final Future<DeleteResourceResponse> response =
          client.newDeleteResourceCommand(resourceKey).send();

      // then
      assertThat(response)
          .describedAs("Expect that process can be deleted for tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldDenyDeleteResourceWhenUnauthorized() throws ExecutionException, InterruptedException {
    // given
    final long resourceKey;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      final Future<DeploymentEvent> deploymentResponse =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send();
      assertThat(deploymentResponse)
          .describedAs("Expect that process was deployed for tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
      resourceKey = deploymentResponse.get().getProcesses().get(0).getProcessDefinitionKey();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<DeleteResourceResponse> response =
          client.newDeleteResourceCommand(resourceKey).send();

      // then
      assertThat(response)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND");
    }
  }

  @Test
  void shouldIncrementProcessVersionPerTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
    }
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_B)
          .send()
          .join();
    }

    try (final var client = createCamundaClient(USER_TENANT_B)) {
      // when
      final var processV2 = Bpmn.createExecutableProcess(processId).startEvent().done();
      final Future<DeploymentEvent> result =
          client
              .newDeployResourceCommand()
              .addProcessModel(processV2, "process.bpmn")
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .succeedsWithin(Duration.ofSeconds(10))
          .describedAs("Process version is incremented for tenant-b but not for tenant-a")
          .extracting(deploymentEvent -> deploymentEvent.getProcesses().get(0))
          .extracting(Process::getVersion, Process::getTenantId)
          .containsExactly(2, TENANT_B);
    }
  }

  @Test
  void shouldAuthorizeCreateProcessInstance() {
    // given
    final long processDefinitionKey;
    try (final var client = createCamundaClient(USER_TENANT_A_AND_B)) {
      processDefinitionKey =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcesses()
              .stream()
              .map(Process::getProcessDefinitionKey)
              .findFirst()
              .orElseThrow();

      // when
      final Future<ProcessInstanceEvent> result =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that process instance can be created as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldNotFindOtherTenantsProcessById() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
    }

    try (final var client = createCamundaClient(USER_TENANT_B)) {
      // when
      final Future<ProcessInstanceEvent> result =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .describedAs("Process definition should exist for tenant-a but not for tenant-b")
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining("Expected to find process definition with process ID")
          .withMessageContaining("but no active definition was found");
    }
  }

  @Test
  void shouldNotFindOtherTenantsProcessByKey() {
    // given
    final long processDefinitionKey;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      processDefinitionKey =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcesses()
              .stream()
              .map(Process::getProcessDefinitionKey)
              .findFirst()
              .orElseThrow();
    }

    try (final var client = createCamundaClient(USER_TENANT_B)) {
      // when
      final Future<ProcessInstanceEvent> result =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .describedAs("Process definition should exist for tenant-a but not for tenant-b")
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining("Expected to find process definition with key")
          .withMessageContaining("but none found");
    }
  }

  @Test
  void shouldNotFindOtherTenantsProcessInCallActivity() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
    }

    try (final var client = createCamundaClient(USER_TENANT_B)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess("parent")
                  .startEvent()
                  .callActivity("call", c -> c.zeebeProcessId(processId))
                  .endEvent()
                  .done(),
              "parent.bpmn")
          .tenantId(TENANT_B)
          .send()
          .join();
    }

    try (final var client = createCamundaClient(USER_TENANT_B)) {
      // when
      client
          .newCreateInstanceCommand()
          .bpmnProcessId("parent")
          .latestVersion()
          .tenantId(TENANT_B)
          .send();

      // then
      Assertions.assertThat(
              RecordingExporter.incidentRecords().withBpmnProcessId("parent").getFirst().getValue())
          .hasErrorMessage(
              "Expected process with BPMN process id '%s' to be deployed, but not found."
                  .formatted(processId));
    }
  }

  /**
   * This test case may become obsolete when we allow shared processes definitions across tenants.
   */
  @Test
  void shouldNotFindOtherTenantsProcessEvenWhenClientIsAuthorizedForTenant() {
    // given
    final long processDefinitionKey;
    try (final var client = createCamundaClient(USER_TENANT_A_AND_B)) {
      processDefinitionKey =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcesses()
              .stream()
              .map(Process::getProcessDefinitionKey)
              .findFirst()
              .orElseThrow();
    }

    try (final var client = createCamundaClient(USER_TENANT_A_AND_B)) {
      // when
      final Future<ProcessInstanceEvent> result =
          client
              .newCreateInstanceCommand()
              .processDefinitionKey(processDefinitionKey)
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .describedAs("Process definition should exist for tenant-a but not for tenant-b")
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining("Expected to find process definition with key")
          .withMessageContaining("but none found");
    }
  }

  @Test
  void shouldStartProcessWhenPublishingMessageForTenant() {
    // given
    final String messageName = "message";
    process =
        Bpmn.createExecutableProcess(processId).startEvent().message(messageName).endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<PublishMessageResponse> result =
          client
              .newPublishMessageCommand()
              .messageName(messageName)
              .withoutCorrelationKey()
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that message can be published as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldDenyPublishMessageWhenUnauthorized() {
    // given
    final String messageName = "message";
    process =
        Bpmn.createExecutableProcess(processId).startEvent().message(messageName).endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<PublishMessageResponse> result =
          client
              .newPublishMessageCommand()
              .messageName(messageName)
              .withoutCorrelationKey()
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to perform operation 'CREATE' on resource 'MESSAGE' for tenant '%s', but user is not assigned to this tenant"
                  .formatted(TENANT_B, USER_TENANT_A));
    }
  }

  @Test
  void shouldStartProcessWhenCorrelatingMessageForTenant() {
    // given
    final String messageName = "message";
    process =
        Bpmn.createExecutableProcess(processId).startEvent().message(messageName).endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<CorrelateMessageResponse> result =
          client
              .newCorrelateMessageCommand()
              .messageName(messageName)
              .withoutCorrelationKey()
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that message can be published as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldDenyCorrelateMessageWhenUnauthorized() {
    // given
    final String messageName = "message";
    process =
        Bpmn.createExecutableProcess(processId).startEvent().message(messageName).endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<CorrelateMessageResponse> result =
          client
              .newCorrelateMessageCommand()
              .messageName(messageName)
              .withoutCorrelationKey()
              .tenantId(TENANT_B)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to correlate message for tenant '%s', but user is not assigned to this tenant."
                  .formatted(TENANT_B));
    }
  }

  @Test
  void shouldActivateJobForTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<ActivateJobsResponse> result =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that job can be activated as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldActivateJobWithProvidedFilterAndTenantIds() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<ActivateJobsResponse> result =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .tenantFilter(TenantFilter.PROVIDED)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that job can be activated with PROVIDED filter and explicit tenant ID")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldActivateJobWithAssignedFilter() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<ActivateJobsResponse> result =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantFilter(TenantFilter.ASSIGNED)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that job can be activated with ASSIGNED filter without specifying tenant IDs")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldOnlyActivateJobsForAssignedTenantsWithAssignedFilter() {
    // given — deploy and create instances for both TENANT_A and TENANT_B
    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      clientA
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      clientA
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
    }
    try (final var clientB = createCamundaClient(USER_TENANT_B)) {
      clientB
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_B)
          .send()
          .join();
      clientB
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_B)
          .send()
          .join();
    }

    // when — user A activates jobs with ASSIGNED filter
    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      final ActivateJobsResponse response =
          clientA
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(10)
              .tenantFilter(TenantFilter.ASSIGNED)
              .send()
              .join();

      // then — only jobs for TENANT_A should be activated, not TENANT_B
      assertThat(response.getJobs())
          .describedAs(
              "Expect only jobs for the assigned tenant to be activated, not jobs for other tenants")
          .isNotEmpty()
          .allSatisfy(job -> assertThat(job.getTenantId()).isEqualTo(TENANT_A));
    }
  }

  @Test
  void shouldDenyActivateJobWhenUnauthorized() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<ActivateJobsResponse> result =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("UNAUTHORIZED")
          .withMessageContaining(
              "Expected to activate job batch for tenants '[tenantA]', but user is not authorized. Authorized tenants are '[");
    }
  }

  @Test
  void shouldPollAndHandleJobsWithProvidedFilter() {
    // given — use a unique job type to isolate from other tests
    final String jobType = "poll-provided-" + UUID.randomUUID();
    final BpmnModelInstance isolatedProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", b -> b.zeebeJobType(jobType))
            .endEvent()
            .done();

    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final var jobsHandled = new AtomicInteger(0);
      try (final var ignored =
          client
              .newWorker()
              .jobType(jobType)
              .handler(
                  (jobClient, job) -> {
                    jobsHandled.incrementAndGet();
                    jobClient.newCompleteCommand(job).send().join();
                  })
              .tenantIds(TENANT_A)
              .tenantFilter(TenantFilter.PROVIDED)
              .open()) {

        // then
        Awaitility.await("job worker with PROVIDED filter should handle the job")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() -> assertThat(jobsHandled.get()).isOne());
      }
    }
  }

  @Test
  void shouldPollAndHandleJobsWithAssignedFilter() {
    // given — use a unique job type to isolate from other tests
    final String jobType = "poll-assigned-" + UUID.randomUUID();
    final BpmnModelInstance isolatedProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", b -> b.zeebeJobType(jobType))
            .endEvent()
            .done();

    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final var jobsHandled = new AtomicInteger(0);
      try (final var ignored =
          client
              .newWorker()
              .jobType(jobType)
              .handler(
                  (jobClient, job) -> {
                    jobsHandled.incrementAndGet();
                    jobClient.newCompleteCommand(job).send().join();
                  })
              .tenantFilter(TenantFilter.ASSIGNED)
              .open()) {

        // then
        Awaitility.await("job worker with ASSIGNED filter should handle the job")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(() -> assertThat(jobsHandled.get()).isOne());
      }
    }
  }

  @Test
  void shouldPollOnlyAssignedTenantsJobsWithAssignedFilter() {
    // given — use a unique job type to isolate from other tests
    final String jobType = "poll-assigned-only-" + UUID.randomUUID();
    final BpmnModelInstance isolatedProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", b -> b.zeebeJobType(jobType))
            .endEvent()
            .done();

    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      clientA
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      clientA
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
    }
    try (final var clientB = createCamundaClient(USER_TENANT_B)) {
      clientB
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_B)
          .send()
          .join();
      clientB
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_B)
          .send()
          .join();
    }

    // when — user A creates worker with ASSIGNED filter
    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      final var jobsHandled = new ConcurrentHashMap<String, Integer>();
      try (final var worker =
          clientA
              .newWorker()
              .jobType(jobType)
              .handler(
                  (jobClient, job) -> {
                    jobsHandled.merge(job.getTenantId(), 1, Integer::sum);
                    jobClient.newCompleteCommand(job).send().join();
                  })
              .tenantFilter(TenantFilter.ASSIGNED)
              .open()) {

        // then — only jobs for TENANT_A should be polled and handled, not TENANT_B
        Awaitility.await(
                "job worker should poll only jobs for assigned tenants, not unauthorized tenants")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(jobsHandled)
                        .containsOnlyKeys(TENANT_A)
                        .extractingByKey(TENANT_A)
                        .isEqualTo(1));
      }
    }
  }

  @Test
  void shouldIgnoreTenantIdsWhenPollingWithAssignedFilter() {
    // given — use a unique job type to isolate from other tests
    final String jobType = "poll-ignore-ids-" + UUID.randomUUID();
    final BpmnModelInstance isolatedProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", b -> b.zeebeJobType(jobType))
            .endEvent()
            .done();

    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      clientA
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      clientA
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
    }
    try (final var clientB = createCamundaClient(USER_TENANT_B)) {
      clientB
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_B)
          .send()
          .join();
      clientB
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_B)
          .send()
          .join();
    }

    // when — user A creates worker with ASSIGNED filter but provides only TENANT_B (which user A
    // is NOT assigned to). If the provided tenant IDs were honoured, no jobs would be returned.
    // With ASSIGNED, the list is ignored and jobs for TENANT_A are returned instead.
    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      final var jobsHandled = new ConcurrentHashMap<String, Integer>();
      try (final var worker =
          clientA
              .newWorker()
              .jobType(jobType)
              .handler(
                  (jobClient, job) -> {
                    jobsHandled.merge(job.getTenantId(), 1, Integer::sum);
                    jobClient.newCompleteCommand(job).send().join();
                  })
              .tenantIds(TENANT_B) // Deliberately excludes TENANT_A — should be ignored
              .tenantFilter(TenantFilter.ASSIGNED)
              .open()) {

        // then — TENANT_A jobs should be polled (from assigned tenants), not TENANT_B
        Awaitility.await("provided tenant IDs should be ignored when ASSIGNED filter is used")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(jobsHandled)
                        .containsOnlyKeys(TENANT_A)
                        .extractingByKey(TENANT_A)
                        .isEqualTo(1));
      }
    }
  }

  @Test
  void shouldPollMultipleTenantsWithProvidedFilter() {
    // given — use a unique job type to isolate from other tests
    final String jobType = "poll-multi-provided-" + UUID.randomUUID();
    final BpmnModelInstance isolatedProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", b -> b.zeebeJobType(jobType))
            .endEvent()
            .done();

    try (final var clientA = createCamundaClient(USER_TENANT_A)) {
      clientA
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      clientA
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
    }
    try (final var clientB = createCamundaClient(USER_TENANT_B)) {
      clientB
          .newDeployResourceCommand()
          .addProcessModel(isolatedProcess, "process.bpmn")
          .tenantId(TENANT_B)
          .send()
          .join();
      clientB
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_B)
          .send()
          .join();
    }

    // when — user with access to both tenants creates worker with PROVIDED filter for both
    try (final var client = createCamundaClient(USER_TENANT_A_AND_B)) {
      final var jobsHandled = new ConcurrentHashMap<String, Integer>();
      try (final var worker =
          client
              .newWorker()
              .jobType(jobType)
              .handler(
                  (jobClient, job) -> {
                    jobsHandled.merge(job.getTenantId(), 1, Integer::sum);
                    jobClient.newCompleteCommand(job).send().join();
                  })
              .tenantIds(TENANT_A, TENANT_B)
              .tenantFilter(TenantFilter.PROVIDED)
              .open()) {

        // then — jobs from both tenants should be polled and handled
        Awaitility.await(
                "job worker with PROVIDED filter should poll jobs from all specified tenants")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(jobsHandled)
                        .containsKeys(TENANT_A, TENANT_B)
                        .allSatisfy((tenant, count) -> assertThat(count).isOne()));
      }
    }
  }

  @Test
  void shouldCompleteJobForTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      final var activatedJob =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .send()
              .join()
              .getJobs()
              .get(0);

      // when
      final Future<CompleteJobResponse> result = client.newCompleteCommand(activatedJob).send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that job can be competed as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldCompleteUserTaskForTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      final var activatedJob =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .send()
              .join()
              .getJobs()
              .get(0);

      // when
      final Future<CompleteJobResponse> result = client.newCompleteCommand(activatedJob).send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that job can be competed as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldUpdateJobTimeoutForTenant() {
    // given
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      final var activatedJob =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .timeout(Duration.ofMinutes(10))
              .send()
              .join()
              .getJobs()
              .get(0);

      // when
      final Future<UpdateTimeoutJobResponse> result =
          client.newUpdateTimeoutCommand(activatedJob).timeout(Duration.ofMinutes(11)).send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that job timeout can be updated as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldNotUpdateJobTimeoutWhenUnauthorized() {
    // given
    final ActivatedJob activatedJob;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
      activatedJob =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .timeout(Duration.ofMinutes(10))
              .send()
              .join()
              .getJobs()
              .get(0);
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<UpdateTimeoutJobResponse> result =
          client.newUpdateTimeoutCommand(activatedJob).timeout(Duration.ofMinutes(11)).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining(
              "Command 'UPDATE' rejected with code 'NOT_FOUND': Expected to update job with key '%d', but no such job was found"
                  .formatted(activatedJob.getKey()));
    }
  }

  @Test
  void shouldNotFindJobWhenUnauthorized() {
    // given
    final ActivatedJob activatedJob;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();
      activatedJob =
          client
              .newActivateJobsCommand()
              .jobType("type")
              .maxJobsToActivate(1)
              .tenantId(TENANT_A)
              .send()
              .join()
              .getJobs()
              .get(0);
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<CompleteJobResponse> result = client.newCompleteCommand(activatedJob).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining(
              "Command 'COMPLETE' rejected with code 'NOT_FOUND': Expected to complete job with key '%d', but no such job was found"
                  .formatted(activatedJob.getKey()));
    }
  }

  @Test
  void shouldResolveIncidentForTenant() {
    // given
    process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .zeebeOutputExpression("assert(foo, foo != null)", "target")
            .endEvent()
            .done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      final var incidentKey =
          RecordingExporter.incidentRecords().withBpmnProcessId(processId).getFirst().getKey();

      // when
      final Future<ResolveIncidentResponse> result =
          client.newResolveIncidentCommand(incidentKey).send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that incident can be resolved as the client has access process of tenant-a")
          .succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldNotFindIncidentForTenantWhenUnauthorized() {
    // given
    process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .zeebeOutputExpression("assert(foo, foo != null)", "target")
            .endEvent()
            .done();
    final long incidentKey;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(processId)
          .latestVersion()
          .tenantId(TENANT_A)
          .send()
          .join();

      incidentKey =
          RecordingExporter.incidentRecords().withBpmnProcessId(processId).getFirst().getKey();
    }

    try (final var client = createCamundaClient(USER_TENANT_B)) {
      // when
      final Future<ResolveIncidentResponse> result =
          client.newResolveIncidentCommand(incidentKey).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining(
              "Command 'RESOLVE' rejected with code 'NOT_FOUND': Expected to resolve incident with key '%d', but no such incident was found"
                  .formatted(incidentKey));
    }
  }

  @Test
  void shouldAllowModifyProcessInstanceForDefaultTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .send()
              .join()
              .getProcessInstanceKey();

      // when
      final Future<ModifyProcessInstanceResponse> response =
          client.newModifyProcessInstanceCommand(processInstanceKey).activateElement("task").send();

      // then
      assertThat(response).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldAllowModifyProcessInstanceForOtherTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcessInstanceKey();

      // when
      final Future<ModifyProcessInstanceResponse> response =
          client.newModifyProcessInstanceCommand(processInstanceKey).activateElement("task").send();

      // then
      assertThat(response).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldRejectModifyProcessInstanceForUnauthorizedTenant() {
    final long processInstanceKey;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcessInstanceKey();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<ModifyProcessInstanceResponse> response =
          client.newModifyProcessInstanceCommand(processInstanceKey).activateElement("task").send();

      // then
      assertThat(response)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining(
              "Expected to modify process instance but no process instance found with key '%d'"
                  .formatted(processInstanceKey));
    }
  }

  @Test
  void shouldAllowMigrateProcessInstanceForDefaultTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();
      final var deploymentResponse =
          client
              .newDeployResourceCommand()
              .addProcessModel(migratedProcess, "migrated-process.bpmn")
              .send()
              .join();
      final long targetProcessDefinitionKey =
          deploymentResponse.getProcesses().get(0).getProcessDefinitionKey();

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .send()
              .join()
              .getProcessInstanceKey();

      // when
      final Future<MigrateProcessInstanceResponse> response =
          client
              .newMigrateProcessInstanceCommand(processInstanceKey)
              .migrationPlan(targetProcessDefinitionKey)
              .addMappingInstruction("task", "migrated-task")
              .send();

      // then
      assertThat(response).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldAllowMigrateProcessInstanceForOtherTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      final var deploymentResponse =
          client
              .newDeployResourceCommand()
              .addProcessModel(migratedProcess, "migrated-process.bpmn")
              .tenantId(TENANT_A)
              .send()
              .join();
      final long targetProcessDefinitionKey =
          deploymentResponse.getProcesses().get(0).getProcessDefinitionKey();

      final long processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcessInstanceKey();

      // when
      final Future<MigrateProcessInstanceResponse> response =
          client
              .newMigrateProcessInstanceCommand(processInstanceKey)
              .migrationPlan(targetProcessDefinitionKey)
              .addMappingInstruction("task", "migrated-task")
              .send();

      // then
      assertThat(response).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldRejectMigrateProcessInstanceForUnauthorizedTenant() {
    final long processInstanceKey;
    final long targetProcessDefinitionKey;
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
      final var deploymentResponse =
          client
              .newDeployResourceCommand()
              .addProcessModel(migratedProcess, "process.bpmn")
              .tenantId(TENANT_A)
              .send()
              .join();
      targetProcessDefinitionKey =
          deploymentResponse.getProcesses().get(0).getProcessDefinitionKey();

      processInstanceKey =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId(processId)
              .latestVersion()
              .tenantId(TENANT_A)
              .send()
              .join()
              .getProcessInstanceKey();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<MigrateProcessInstanceResponse> response =
          client
              .newMigrateProcessInstanceCommand(processInstanceKey)
              .migrationPlan(targetProcessDefinitionKey)
              .addMappingInstruction("task", "migrated-task")
              .send();

      // then
      assertThat(response)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining(
              String.format(
                  "Expected to migrate process instance but no process instance found with key '%d'",
                  processInstanceKey));
    }
  }

  @Test
  void shouldAllowEvaluateDecisionForDefaultTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addResourceFromClasspath("dmn/decision-table.dmn")
          .send()
          .join();

      // when
      final Future<EvaluateDecisionResponse> response =
          client
              .newEvaluateDecisionCommand()
              .decisionId("jedi_or_sith")
              .variable("lightsaberColor", "blue")
              .send();
      // then
      assertThat(response).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldAllowEvaluateDecisionForCustomTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addResourceFromClasspath("dmn/decision-table.dmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<EvaluateDecisionResponse> response =
          client
              .newEvaluateDecisionCommand()
              .decisionId("jedi_or_sith")
              .variable("lightsaberColor", "blue")
              .tenantId(TENANT_A)
              .send();
      // then
      assertThat(response).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldNotFindEvaluateDecisionForCustomTenant() {
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addResourceFromClasspath("dmn/decision-table.dmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<EvaluateDecisionResponse> response =
          client
              .newEvaluateDecisionCommand()
              .decisionId("jedi_or_sith")
              .variable("lightsaberColor", "blue")
              .tenantId(TENANT_B)
              .send();
      // then
      assertThat(response)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("NOT_FOUND")
          .withMessageContaining(
              "Expected to evaluate decision 'jedi_or_sith', but no decision found for id 'jedi_or_sith'");
    }
  }

  @Test
  void shouldStartInstanceWhenBroadcastSignalForTenant() {
    final String signalName = "signal";
    process =
        Bpmn.createExecutableProcess(processId).startEvent().signal(signalName).endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();

      // when
      final Future<BroadcastSignalResponse> result =
          client.newBroadcastSignalCommand().signalName(signalName).tenantId(TENANT_A).send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that signal can be broadcast as the client has access to the process of 'tenant-a'")
          .succeedsWithin(Duration.ofSeconds(20));
    }
  }

  @Test
  void shouldDenyBroadcastSignalWhenUnauthorized() {
    final String signalName = "signal";
    process =
        Bpmn.createExecutableProcess(processId).startEvent().signal(signalName).endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<BroadcastSignalResponse> result =
          client.newBroadcastSignalCommand().signalName(signalName).tenantId(TENANT_A).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to broadcast signal for tenant '%s', but user is not assigned to this tenant."
                  .formatted(TENANT_A));
    }
  }

  @Test
  void shouldAllowAssignUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var clientTenantB = createCamundaClient(USER_TENANT_A_AND_B)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);

      // when
      final Future<AssignUserTaskResponse> result =
          clientTenantB.newAssignUserTaskCommand(userTaskKey).assignee("Skeletor").send();

      // then
      assertThat(result).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldRejectAssignUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var skeletorClient = createCamundaClient(USER_WITHOUT_TENANT)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);

      // when
      final Future<AssignUserTaskResponse> result =
          skeletorClient.newAssignUserTaskCommand(userTaskKey).assignee("Skeletor").send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .havingCause()
          .asInstanceOf(InstanceOfAssertFactories.throwable(ProblemException.class))
          .returns(HttpStatus.SC_NOT_FOUND, ProblemException::code);
    }
  }

  @Test
  void shouldAllowCompleteUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var clientTenantB = createCamundaClient(USER_TENANT_A_AND_B)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);

      // when
      final Future<CompleteUserTaskResponse> result =
          clientTenantB.newCompleteUserTaskCommand(userTaskKey).send();

      // then
      assertThat(result).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldRejectCompleteUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var invalidClient = createCamundaClient(USER_WITHOUT_TENANT)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);

      // when
      final Future<CompleteUserTaskResponse> result =
          invalidClient.newCompleteUserTaskCommand(userTaskKey).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .havingCause()
          .asInstanceOf(InstanceOfAssertFactories.throwable(ProblemException.class))
          .returns(HttpStatus.SC_NOT_FOUND, ProblemException::code);
    }
  }

  @Test
  void shouldAllowUnassignUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var clientTenantB = createCamundaClient(USER_TENANT_A_AND_B)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);
      clientTenantA.newAssignUserTaskCommand(userTaskKey).assignee("Skeletor").send().join();

      // when
      final Future<UnassignUserTaskResponse> result =
          clientTenantB.newUnassignUserTaskCommand(userTaskKey).send();

      // then
      assertThat(result).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldRejectUnassignUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var invalidClient = createCamundaClient(USER_WITHOUT_TENANT)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);
      clientTenantA.newAssignUserTaskCommand(userTaskKey).assignee("Skeletor").send().join();

      // when
      final Future<UnassignUserTaskResponse> result =
          invalidClient.newUnassignUserTaskCommand(userTaskKey).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .havingCause()
          .asInstanceOf(InstanceOfAssertFactories.throwable(ProblemException.class))
          .returns(HttpStatus.SC_NOT_FOUND, ProblemException::code);
    }
  }

  @Test
  void shouldAllowUpdateUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var clientTenantB = createCamundaClient(USER_TENANT_A_AND_B)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);

      // when
      final Future<UpdateUserTaskResponse> result =
          clientTenantB.newUpdateUserTaskCommand(userTaskKey).candidateUsers("Skeletor").send();

      // then
      assertThat(result).succeedsWithin(Duration.ofSeconds(10));
    }
  }

  @Test
  void shouldRejectUpdateUserTaskForTenant() {
    try (final var clientTenantA = createCamundaClient(USER_TENANT_A);
        final var invalidClient = createCamundaClient(USER_WITHOUT_TENANT)) {
      // given
      final var resourceHelper = new ZeebeResourcesHelper(clientTenantA);
      final var userTaskKey = resourceHelper.createSingleUserTask(TENANT_A);

      // when
      final Future<UpdateUserTaskResponse> result =
          invalidClient.newUpdateUserTaskCommand(userTaskKey).candidateUsers("Skeletor").send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .havingCause()
          .asInstanceOf(InstanceOfAssertFactories.throwable(ProblemException.class))
          .returns(HttpStatus.SC_NOT_FOUND, ProblemException::code);
    }
  }

  @Test
  void shouldStartInstanceWhenEvaluatingConditionalForTenant() {
    process =
        Bpmn.createExecutableProcess(processId).startEvent().condition("x > 50").endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      final DeploymentEvent deployment =
          client
              .newDeployResourceCommand()
              .addProcessModel(process, "process.bpmn")
              .tenantId(TENANT_A)
              .send()
              .join();

      final long processDefinitionKey = deployment.getProcesses().get(0).getProcessDefinitionKey();

      // when
      final Future<EvaluateConditionalResponse> result =
          client
              .newEvaluateConditionalCommand()
              .variables(Map.of("x", 100))
              .processDefinitionKey(processDefinitionKey)
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that conditional can be evaluated and a process instance can be started as the client has access to the process of 'tenant-a'")
          .succeedsWithin(Duration.ofSeconds(20))
          .satisfies(
              response -> {
                assertThat(response.getConditionalEvaluationKey()).isPositive();
                assertThat(response.getTenantId()).isEqualTo(TENANT_A);
                assertThat(response.getProcessInstances()).hasSize(1);
                assertThat(response.getProcessInstances().getFirst().getProcessDefinitionKey())
                    .isPositive();
              });
    }
  }

  @Test
  void shouldRejectEvaluateConditionalWhenUnauthorized() {
    process =
        Bpmn.createExecutableProcess(processId).startEvent().condition("x > 50").endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client
          .newDeployResourceCommand()
          .addProcessModel(process, "process.bpmn")
          .tenantId(TENANT_A)
          .send()
          .join();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_B)) {
      final Future<EvaluateConditionalResponse> result =
          client
              .newEvaluateConditionalCommand()
              .variables(Map.of("x", 100))
              .tenantId(TENANT_A)
              .send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to evaluate conditional for tenant '%s', but user is not assigned to this tenant."
                  .formatted(TENANT_A));
    }
  }

  @Test
  void shouldStartInstanceWhenEvaluatingConditionalForDefaultTenant() {
    process =
        Bpmn.createExecutableProcess(processId).startEvent().condition("x > 50").endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      final DeploymentEvent deployment =
          client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();

      final long processDefinitionKey = deployment.getProcesses().get(0).getProcessDefinitionKey();

      // when
      final Future<EvaluateConditionalResponse> result =
          client
              .newEvaluateConditionalCommand()
              .variables(Map.of("x", 100))
              .processDefinitionKey(processDefinitionKey)
              .send();

      // then
      assertThat(result)
          .describedAs(
              "Expect that conditional can be evaluated and a process instance can be started for the default tenant")
          .succeedsWithin(Duration.ofSeconds(20))
          .satisfies(
              response -> {
                assertThat(response.getConditionalEvaluationKey()).isPositive();
                assertThat(response.getTenantId()).isEqualTo(DEFAULT_TENANT);
                assertThat(response.getProcessInstances()).hasSize(1);
                assertThat(response.getProcessInstances().getFirst().getProcessDefinitionKey())
                    .isPositive();
              });
    }
  }

  @Test
  void shouldRejectEvaluateConditionalForDefaultTenantWhenUnauthorized() {
    process =
        Bpmn.createExecutableProcess(processId).startEvent().condition("x > 50").endEvent().done();
    try (final var client = createCamundaClient(USER_TENANT_A)) {
      // given
      client.newDeployResourceCommand().addProcessModel(process, "process.bpmn").send().join();
    }

    // when
    try (final var client = createCamundaClient(USER_TENANT_A_WITHOUT_DEFAULT_TENANT)) {
      final Future<EvaluateConditionalResponse> result =
          client.newEvaluateConditionalCommand().variables(Map.of("x", 100)).send();

      // then
      assertThat(result)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableThat()
          .withMessageContaining("FORBIDDEN")
          .withMessageContaining(
              "Expected to evaluate conditional for tenant '%s', but user is not assigned to this tenant."
                  .formatted(DEFAULT_TENANT));
    }
  }

  private static Stream<Named<UnaryOperator<TopologyRequestStep1>>> provideTopologyCases() {
    return Stream.of(
        Named.of("grpc", TopologyRequestStep1::useGrpc),
        Named.of("rest", TopologyRequestStep1::useRest));
  }

  //
  /**
   * Creates a new Camunda Client with the given user. Note that the username and password are equal
   */
  private static CamundaClient createCamundaClient(final String user) {
    return BROKER
        .newClientBuilder()
        .credentialsProvider(
            new BasicAuthCredentialsProviderBuilder().username(user).password(user).build())
        .defaultRequestTimeout(Duration.ofSeconds(10))
        .preferRestOverGrpc(true)
        .build();
  }

  /**
   * Creates a tenant and assigns the provided users
   *
   * @param client The camunda client to create the association with
   * @param tenantId The id of the tenant to create
   * @param usernames The usernames of the users to associate the tenant with
   */
  private static void createTenantAndAssignUsers(
      final CamundaClient client, final String tenantId, final String... usernames) {
    client.newCreateTenantCommand().tenantId(tenantId).name(tenantId).send().join();
    assignUsersToTenant(client, tenantId, usernames);
  }

  /**
   * Assigns the provided users to a given tenant
   *
   * @param client The camunda client to create the association with
   * @param tenantId The id of the tenant to create
   * @param usernames The usernames of the users to associate the tenant with
   */
  private static void assignUsersToTenant(
      final CamundaClient client, final String tenantId, final String... usernames) {
    Arrays.stream(usernames)
        .forEach(
            username ->
                client
                    .newAssignUserToTenantCommand()
                    .username(username)
                    .tenantId(tenantId)
                    .send()
                    .join());
  }
}
