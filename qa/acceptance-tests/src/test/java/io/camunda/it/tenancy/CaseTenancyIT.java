/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.tenancy;

import static io.camunda.it.util.TestHelper.deployProcessForTenantAndWaitForIt;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.filter.CaseFilter;
import io.camunda.client.api.search.response.Case;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.TenantDefinition;
import io.camunda.qa.util.auth.TestTenant;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseTenancyIT {

  private static final String PROCESS_ID =
      "caseTenancy-" + UUID.randomUUID().toString().substring(0, 8);
  private static final String PASSWORD = "password";
  private static final String USER1 = "user1";
  private static final String TENANT_A = "tenantA";
  private static final String TENANT_B = "tenantB";

  @MultiDbTestApplication
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withMultiTenancyEnabled()
          .withAuthenticatedAccess();

  /** user1 is assigned to TENANT_A only. */
  @UserDefinition
  private static final TestUser USER1_USER = new TestUser(USER1, PASSWORD, List.of());

  @TenantDefinition
  private static final TestTenant TENANT_A_DEF =
      new TestTenant(TENANT_A)
          .setName(TENANT_A)
          .addUsers(InitializationConfiguration.DEFAULT_USER_USERNAME, USER1);

  @TenantDefinition
  private static final TestTenant TENANT_B_DEF =
      new TestTenant(TENANT_B)
          .setName(TENANT_B)
          .addUsers(InitializationConfiguration.DEFAULT_USER_USERNAME);

  @BeforeAll
  static void setUp(@Authenticated final CamundaClient adminClient) {
    final var model =
        Bpmn.createExecutableProcess(PROCESS_ID)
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
    deployProcessForTenantAndWaitForIt(adminClient, model, PROCESS_ID + "-a.bpmn", TENANT_A);
    deployProcessForTenantAndWaitForIt(adminClient, model, PROCESS_ID + "-b.bpmn", TENANT_B);
    // tenantB first, so the tenant sort differs from the key order
    startCase(adminClient, TENANT_B);
    startCase(adminClient, TENANT_A);

    Awaitility.await("both cases should be searchable")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(searchCaseTenantIds(adminClient, f -> f.processDefinitionId(PROCESS_ID)))
                    .containsExactlyInAnyOrder(TENANT_A, TENANT_B));
  }

  @Test
  void shouldReturnOnlyCasesOfAssignedTenants(@Authenticated(USER1) final CamundaClient client) {
    // when
    final var tenantIds = searchCaseTenantIds(client, f -> f.processDefinitionId(PROCESS_ID));

    // then
    assertThat(tenantIds).containsExactly(TENANT_A);
  }

  @Test
  void shouldGetCaseByKeyOnlyWithinAssignedTenant(
      @Authenticated final CamundaClient adminClient,
      @Authenticated(USER1) final CamundaClient client) {
    // given
    final var ownCase =
        client
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID).tenantId(TENANT_A))
            .execute()
            .singleItem();
    final var otherTenantCase =
        adminClient
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID).tenantId(TENANT_B))
            .execute()
            .singleItem();

    // when / then
    assertThat(client.newCaseGetRequest(ownCase.getCaseKey()).execute().getTenantId())
        .isEqualTo(TENANT_A);
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(otherTenantCase.getCaseKey()).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(404));
  }

  @Test
  void shouldFilterByTenantId(@Authenticated final CamundaClient client) {
    // when
    final var tenantIds =
        searchCaseTenantIds(client, f -> f.processDefinitionId(PROCESS_ID).tenantId(TENANT_B));

    // then
    assertThat(tenantIds).containsExactly(TENANT_B);
  }

  @Test
  void shouldSortByTenantId(@Authenticated final CamundaClient client) {
    // when
    final var ascending =
        client
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID))
            .sort(s -> s.tenantId().asc())
            .send()
            .join();
    final var descending =
        client
            .newCaseSearchRequest()
            .filter(f -> f.processDefinitionId(PROCESS_ID))
            .sort(s -> s.tenantId().desc())
            .send()
            .join();

    // then
    assertThat(ascending.items()).extracting(Case::getTenantId).containsExactly(TENANT_A, TENANT_B);
    assertThat(descending.items())
        .extracting(Case::getTenantId)
        .containsExactly(TENANT_B, TENANT_A);
  }

  private static void startCase(final CamundaClient client, final String tenantId) {
    client
        .newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .tenantId(tenantId)
        .variables(Map.of("caseTitle", "Case of " + tenantId))
        .execute();
  }

  private static List<String> searchCaseTenantIds(
      final CamundaClient client, final Consumer<CaseFilter> filter) {
    return client.newCaseSearchRequest().filter(filter).send().join().items().stream()
        .map(Case::getTenantId)
        .toList();
  }
}
