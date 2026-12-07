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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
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
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

@MultiDbTest
// RDBMS does not read cases yet. Remove this annotation once
// https://github.com/camunda/camunda/issues/66836 lands.
@DisabledIfSystemProperty(named = "test.integration.camunda.database.type", matches = "rdbms.*$")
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
  static void setUp(@Authenticated final CamundaClient adminClient) throws Exception {
    final var model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase("caseTitle")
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
    startCase(adminClient, TENANT_A);
    startCase(adminClient, TENANT_B);

    Awaitility.await("both cases should be searchable")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(
                        searchCaseTenantIds(
                            adminClient,
                            InitializationConfiguration.DEFAULT_USER_USERNAME,
                            InitializationConfiguration.DEFAULT_USER_PASSWORD,
                            Map.of()))
                    .containsExactlyInAnyOrder(TENANT_A, TENANT_B));
  }

  @Test
  void shouldReturnOnlyCasesOfAssignedTenants(@Authenticated(USER1) final CamundaClient client)
      throws Exception {
    // when
    final var tenantIds = searchCaseTenantIds(client, USER1, PASSWORD, Map.of());

    // then
    assertThat(tenantIds).containsExactly(TENANT_A);
  }

  @Test
  void shouldFilterByTenantId(@Authenticated final CamundaClient client) throws Exception {
    // when
    final var tenantIds =
        searchCaseTenantIds(
            client,
            InitializationConfiguration.DEFAULT_USER_USERNAME,
            InitializationConfiguration.DEFAULT_USER_PASSWORD,
            Map.of("tenantId", TENANT_B));

    // then
    assertThat(tenantIds).containsExactly(TENANT_B);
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

  /**
   * Temporary raw HTTP call to {@code POST /v2/cases/search}. Replace it with the Java client case
   * search, which follows in a separate PR for https://github.com/camunda/camunda/issues/66834.
   *
   * <p>Authenticates as the given user and returns the tenant ids of the returned cases of this
   * test's process.
   */
  private static List<String> searchCaseTenantIds(
      final CamundaClient camundaClient,
      final String username,
      final String password,
      final Map<String, Object> filter)
      throws Exception {
    final var objectMapper =
        new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    final var scopedFilter = new java.util.HashMap<>(filter);
    scopedFilter.put("processDefinitionId", PROCESS_ID);
    final var body = objectMapper.writeValueAsString(Map.of("filter", scopedFilter));
    final var request =
        HttpRequest.newBuilder()
            .uri(createUri(camundaClient, "v2/cases/search"))
            .header("Content-Type", "application/json")
            .header(
                "Authorization",
                "Basic "
                    + Base64.getEncoder()
                        .encodeToString(
                            (username + ":" + password).getBytes(StandardCharsets.UTF_8)))
            .POST(BodyPublishers.ofString(body))
            .build();
    final var response = HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200);

    final JsonNode root = objectMapper.readTree(response.body());
    return StreamSupport.stream(root.get("items").spliterator(), false)
        .map(item -> item.get("tenantId").asText())
        .toList();
  }

  private static URI createUri(final CamundaClient client, final String path)
      throws URISyntaxException {
    final String base = client.getConfiguration().getRestAddress().toString();
    final String separator = base.endsWith("/") ? "" : "/";
    return new URI(base + separator + path);
  }
}
