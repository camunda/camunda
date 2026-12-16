/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.variablehistory;

import static io.camunda.client.api.search.enums.PermissionType.UPDATE_PROCESS_INSTANCE;
import static io.camunda.client.api.search.enums.ResourceType.PROCESS_DEFINITION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

/**
 * Verifies that the variable history is on by default: the cluster has no audit log configuration,
 * and a user's variable change is returned by the history search. Basic authentication is enough,
 * because the test needs only a user.
 */
@MultiDbTest
@DisabledIfSystemProperty(named = "test.integration.camunda.database.type", matches = "(?i)rdbms.*")
@DisabledIfSystemProperty(named = "test.integration.camunda.database.type", matches = "(?i)aws_os")
class VariableHistoryDefaultIT {

  // no audit log configuration, so the default of the switch applies
  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withBasicAuth().withAuthorizationsEnabled();

  private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
  private static final String USERNAME = "history-default-user";
  private static final String PASSWORD = "password";
  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final ObjectMapper MAPPER = new ObjectMapper();

  @UserDefinition
  private static final TestUser USER =
      new TestUser(
          USERNAME,
          PASSWORD,
          List.of(new Permissions(PROCESS_DEFINITION, UPDATE_PROCESS_INSTANCE, List.of("*"))));

  private static CamundaClient client;

  @BeforeAll
  static void skipInPhysicalTenantMode() {
    // the clients write through the path of the physical tenant, the search below does not
    assumeThat(CamundaMultiDBExtension.getPhysicalTenant()).isNull();
  }

  @Test
  void shouldRecordAUsersVariableChangeWithTheDefaultConfiguration(
      @Authenticated(USERNAME) final CamundaClient user) throws Exception {
    // given a process instance that waits for a job
    final var processId = "variable-history-default-" + RUN;
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("wait", t -> t.zeebeJobType("wait-" + RUN))
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    final long processInstanceKey =
        client
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .send()
            .join()
            .getProcessInstanceKey();

    // when a user sets a variable
    user.newSetVariablesCommand(processInstanceKey)
        .variables(Map.of("approved", true))
        .send()
        .join();

    // then the history returns the change, with the user as the actor
    Awaitility.await("history of the user's change")
        .atMost(TIMEOUT)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(history(processInstanceKey))
                    .extracting(
                        i -> i.get("name").asText(),
                        i -> i.get("value").asText(),
                        i -> i.get("operationType").asText(),
                        i -> i.get("variableOperationType").asText(),
                        i -> i.get("actorType").asText(),
                        i -> i.get("actorId").asText())
                    .containsExactly(tuple("approved", "true", "CREATE", "API", "USER", USERNAME)));
  }

  private static List<JsonNode> history(final long processInstanceKey) throws Exception {
    final var body =
        Map.of("filter", Map.of("processInstanceKey", String.valueOf(processInstanceKey)));
    final var base = BROKER.restAddress().toString();
    final var credentials =
        InitializationConfiguration.DEFAULT_USER_USERNAME
            + ":"
            + InitializationConfiguration.DEFAULT_USER_PASSWORD;
    final var request =
        HttpRequest.newBuilder()
            .uri(URI.create(base + (base.endsWith("/") ? "" : "/") + "v2/variables/history/search"))
            .header(
                "Authorization",
                "Basic "
                    + Base64.getEncoder()
                        .encodeToString(credentials.getBytes(StandardCharsets.UTF_8)))
            .header("Content-Type", "application/json")
            .POST(BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
            .build();
    final var response = HTTP.send(request, BodyHandlers.ofString());
    assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200);
    return StreamSupport.stream(MAPPER.readTree(response.body()).get("items").spliterator(), false)
        .toList();
  }
}
