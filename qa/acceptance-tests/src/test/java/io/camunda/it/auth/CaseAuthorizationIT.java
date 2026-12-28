/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth;

import static io.camunda.client.api.search.enums.PermissionType.READ_CASE;
import static io.camunda.client.api.search.enums.PermissionType.READ_PROCESS_INSTANCE;
import static io.camunda.client.api.search.enums.ResourceType.PROCESS_DEFINITION;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.response.Case;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseAuthorizationIT {

  private static final String RUN_ID = UUID.randomUUID().toString().substring(0, 8);
  private static final String PROCESS_ID_A = "caseAuthA-" + RUN_ID;
  private static final String PROCESS_ID_B = "caseAuthB-" + RUN_ID;
  private static final String PASSWORD = "password";
  private static final String AUTHORIZED_USERNAME = "authorizedUser";
  private static final String UNAUTHORIZED_USERNAME = "unauthorizedUser";
  private static final String CASE_WORKER_USERNAME = "caseWorker";
  private static final String MIXED_GRANTS_USERNAME = "mixedGrantsUser";

  @MultiDbTestApplication
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withBasicAuth().withAuthorizationsEnabled();

  // authorizedUser may read process instances (and therefore cases) of PROCESS_ID_A only
  @UserDefinition
  private static final TestUser AUTHORIZED_USER =
      new TestUser(
          AUTHORIZED_USERNAME,
          PASSWORD,
          List.of(
              new Permissions(PROCESS_DEFINITION, READ_PROCESS_INSTANCE, List.of(PROCESS_ID_A))));

  @UserDefinition
  private static final TestUser UNAUTHORIZED_USER =
      new TestUser(UNAUTHORIZED_USERNAME, PASSWORD, List.of());

  @UserDefinition
  private static final TestUser CASE_WORKER =
      new TestUser(
          CASE_WORKER_USERNAME,
          PASSWORD,
          List.of(new Permissions(PROCESS_DEFINITION, READ_CASE, List.of(PROCESS_ID_A))));

  // one process readable through each permission: the search must return the union of both
  @UserDefinition
  private static final TestUser MIXED_GRANTS_USER =
      new TestUser(
          MIXED_GRANTS_USERNAME,
          PASSWORD,
          List.of(
              new Permissions(PROCESS_DEFINITION, READ_CASE, List.of(PROCESS_ID_A)),
              new Permissions(PROCESS_DEFINITION, READ_PROCESS_INSTANCE, List.of(PROCESS_ID_B))));

  @BeforeAll
  static void setUp(@Authenticated final CamundaClient adminClient) {
    deployCaseProcess(adminClient, PROCESS_ID_A);
    deployCaseProcess(adminClient, PROCESS_ID_B);
    startCase(adminClient, PROCESS_ID_A);
    startCase(adminClient, PROCESS_ID_B);

    Awaitility.await("both cases and their stages should be searchable")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var cases = searchCases(adminClient);
              assertThat(cases)
                  .extracting(Case::getProcessDefinitionId)
                  .containsExactlyInAnyOrder(PROCESS_ID_A, PROCESS_ID_B);
              assertThat(cases).allSatisfy(item -> assertThat(item.getStages()).hasSize(1));
            });
  }

  @Test
  void shouldReturnAllCasesForAdmin(@Authenticated final CamundaClient client) {
    // when
    final var processIds = searchCaseProcessIds(client);

    // then
    assertThat(processIds).containsExactlyInAnyOrder(PROCESS_ID_A, PROCESS_ID_B);
  }

  @Test
  void shouldReturnOnlyPermittedCases(
      @Authenticated(AUTHORIZED_USERNAME) final CamundaClient client) {
    // when
    final var processIds = searchCaseProcessIds(client);

    // then
    assertThat(processIds).containsExactly(PROCESS_ID_A);
  }

  @Test
  void shouldGetOnlyCasesOfPermittedDefinitions(
      @Authenticated final CamundaClient adminClient,
      @Authenticated(AUTHORIZED_USERNAME) final CamundaClient client) {
    // given
    final var permitted =
        adminClient
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID_A))
            .execute()
            .singleItem();
    final var forbidden =
        adminClient
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID_B))
            .execute()
            .singleItem();

    // when / then
    assertThat(client.newCaseGetRequest(permitted.getCaseKey()).execute().getProcessDefinitionId())
        .isEqualTo(PROCESS_ID_A);
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(forbidden.getCaseKey()).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(403));
  }

  @Test
  void shouldDenyGetByKeyWithoutAnyReadPermission(
      @Authenticated final CamundaClient adminClient,
      @Authenticated(UNAUTHORIZED_USERNAME) final CamundaClient client) {
    // given
    final var existingCase =
        adminClient
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID_A))
            .execute()
            .singleItem();

    // when / then
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(existingCase.getCaseKey()).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(403));
  }

  @Test
  void shouldReturnTheStagesOfPermittedCases(
      @Authenticated(AUTHORIZED_USERNAME) final CamundaClient client) {
    // when
    final var cases = searchCases(client);

    // then
    assertThat(cases).hasSize(1);
    final var stages = cases.get(0).getStages();
    assertThat(stages)
        .as("a wrong stage authorization query would return the permitted case without stages")
        .hasSize(1);
    assertThat(stages.get(0).getElementId()).isEqualTo("stage");
  }

  @Test
  void shouldReturnNoCasesWithoutPermission(
      @Authenticated(UNAUTHORIZED_USERNAME) final CamundaClient client) {
    // when
    final var processIds = searchCaseProcessIds(client);

    // then
    assertThat(processIds).isEmpty();
  }

  @Test
  void shouldReturnOnlyCasesPermittedByReadCase(
      @Authenticated(CASE_WORKER_USERNAME) final CamundaClient client) {
    // when
    final var processIds = searchCaseProcessIds(client);

    // then
    assertThat(processIds).containsExactly(PROCESS_ID_A);
  }

  @Test
  void shouldGetOnlyCasesPermittedByReadCase(
      @Authenticated final CamundaClient adminClient,
      @Authenticated(CASE_WORKER_USERNAME) final CamundaClient client) {
    // given
    final var permitted = findCase(adminClient, PROCESS_ID_A);
    final var forbidden = findCase(adminClient, PROCESS_ID_B);

    // when / then
    assertThat(client.newCaseGetRequest(permitted.getCaseKey()).execute().getProcessDefinitionId())
        .isEqualTo(PROCESS_ID_A);
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(forbidden.getCaseKey()).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(403));
  }

  @Test
  void shouldNotGrantProcessInstancesWithReadCase(
      @Authenticated final CamundaClient adminClient,
      @Authenticated(CASE_WORKER_USERNAME) final CamundaClient client) {
    // given
    Awaitility.await("the process instance of the case should be searchable")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(
                        adminClient
                            .newProcessInstanceSearchRequest()
                            .filter(f -> f.processDefinitionId(PROCESS_ID_A))
                            .send()
                            .join()
                            .items())
                    .hasSize(1));

    // when
    final var processInstances =
        client
            .newProcessInstanceSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID_A))
            .send()
            .join()
            .items();

    // then
    assertThat(processInstances).isEmpty();
  }

  @Test
  void shouldReturnCasesPermittedByEitherPermission(
      @Authenticated(MIXED_GRANTS_USERNAME) final CamundaClient client) {
    // when
    final var processIds = searchCaseProcessIds(client);

    // then
    assertThat(processIds).containsExactlyInAnyOrder(PROCESS_ID_A, PROCESS_ID_B);
  }

  @Test
  void shouldGetCasesPermittedByEitherPermission(
      @Authenticated final CamundaClient adminClient,
      @Authenticated(MIXED_GRANTS_USERNAME) final CamundaClient client) {
    // given
    final var viaReadCase = findCase(adminClient, PROCESS_ID_A);
    final var viaReadProcessInstance = findCase(adminClient, PROCESS_ID_B);

    // when / then
    assertThat(
            client.newCaseGetRequest(viaReadCase.getCaseKey()).execute().getProcessDefinitionId())
        .isEqualTo(PROCESS_ID_A);
    assertThat(
            client
                .newCaseGetRequest(viaReadProcessInstance.getCaseKey())
                .execute()
                .getProcessDefinitionId())
        .isEqualTo(PROCESS_ID_B);
  }

  private static Case findCase(final CamundaClient adminClient, final String processId) {
    return adminClient
        .newCaseSearchRequest()
        .filter(f -> f.processDefinitionId(processId))
        .execute()
        .singleItem();
  }

  private static void deployCaseProcess(final CamundaClient client, final String processId) {
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                "stage",
                stage ->
                    stage
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .userTask("wait")
                        .endEvent())
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
  }

  private static void startCase(final CamundaClient client, final String processId) {
    client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(java.util.Map.of("caseTitle", "Case of " + processId))
        .execute();
  }

  private static List<String> searchCaseProcessIds(final CamundaClient client) {
    return searchCases(client).stream().map(Case::getProcessDefinitionId).toList();
  }

  private static List<Case> searchCases(final CamundaClient client) {
    return client.newCaseSearchRequest().page(p -> p.limit(100)).send().join().items().stream()
        .filter(item -> item.getProcessDefinitionId().endsWith(RUN_ID))
        .toList();
  }
}
