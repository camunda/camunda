/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.cases;

import static io.camunda.it.util.TestHelper.DEFAULT_TENANT_ID;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.sendRawSearchRequest;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.camunda.client.CamundaClient;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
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
class CaseSearchIT {

  // The raw HTTP search helper is temporary. Replace it with the Java client case search, which
  // follows in a separate PR for https://github.com/camunda/camunda/issues/66834.
  private static final String SEARCH_PATH = "v2/cases/search";
  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";

  private static CamundaClient client;

  private static String caseProcessId;
  private static String businessIdAlice;
  private static String businessIdBob;
  private static long processInstanceKeyAlice;
  private static long processInstanceKeyBob;
  private static long ordinaryProcessInstanceKey;

  @BeforeAll
  static void setUp() {
    final var runId = UUID.randomUUID().toString().substring(0, 8);
    caseProcessId = "caseSearch-" + runId;
    final var ordinaryProcessId = "caseSearchOrdinary-" + runId;
    businessIdAlice = "LA-" + runId + "-1";
    businessIdBob = "LA-" + runId + "-2";

    final var caseProcess =
        Bpmn.createExecutableProcess(caseProcessId)
            .zeebeCase("caseTitle")
            .startEvent()
            .subProcess(
                STAGE_ONE,
                stage ->
                    stage
                        .name("Stage one")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .userTask("wait")
                        .endEvent())
            .subProcess(
                STAGE_TWO,
                stage ->
                    stage
                        .name("Stage two")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var ordinaryProcess =
        Bpmn.createExecutableProcess(ordinaryProcessId)
            .startEvent()
            .userTask("wait")
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, caseProcess, caseProcessId + ".bpmn");
    deployProcessAndWaitForIt(client, ordinaryProcess, ordinaryProcessId + ".bpmn");

    processInstanceKeyAlice = startCase("Loan for Alice", businessIdAlice);
    processInstanceKeyBob = startCase("Loan for Bob", businessIdBob);
    ordinaryProcessInstanceKey =
        startProcessInstance(client, ordinaryProcessId).getProcessInstanceKey();

    Awaitility.await("both cases and their stages should be searchable")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items = search(Map.of("processDefinitionId", caseProcessId)).get("items");
              assertThat(items).hasSize(2);
              items.forEach(item -> assertThat(item.get("stages")).hasSize(2));
            });
  }

  @Test
  void shouldReturnCasesWithTheirStages() {
    // when
    final var response = searchCases(Map.of());

    // then
    assertThat(response.get("items")).hasSize(2);
    for (final JsonNode item : response.get("items")) {
      assertThat(item.fieldNames())
          .toIterable()
          .containsExactlyInAnyOrder(
              "caseKey",
              "processInstanceKey",
              "processDefinitionId",
              "tenantId",
              "businessId",
              "title",
              "state",
              "stages");
      assertThat(item.get("processDefinitionId").asText()).isEqualTo(caseProcessId);
      assertThat(item.get("tenantId").asText()).isEqualTo(DEFAULT_TENANT_ID);
      assertThat(item.get("state").asText()).isEqualTo("ACTIVE");

      final var stages = item.get("stages");
      assertThat(stages).hasSize(2);
      final var stageOne = stage(stages, STAGE_ONE);
      final var stageTwo = stage(stages, STAGE_TWO);
      // start and nextStageIds are not asserted because the engine does not write the stage graph
      // yet. End-to-end coverage is tracked in https://github.com/camunda/camunda/issues/66838.
      assertThat(stageOne.fieldNames())
          .toIterable()
          .containsExactlyInAnyOrder(
              "elementId", "name", "start", "alternative", "state", "nextStageIds");
      assertThat(stageOne.get("name").asText()).isEqualTo("Stage one");
      assertThat(stageTwo.get("name").asText()).isEqualTo("Stage two");
      assertThat(stageOne.get("alternative").asBoolean()).isFalse();
      assertThat(stageTwo.get("alternative").asBoolean()).isFalse();
      assertThat(stageOne.get("state").asText()).isEqualTo("NOT_STARTED");
      assertThat(stageTwo.get("state").asText()).isEqualTo("NOT_STARTED");
    }
    assertThat(titles(response)).containsExactlyInAnyOrder("Loan for Alice", "Loan for Bob");
  }

  @Test
  void shouldNotReturnCaseForOrdinaryProcessInstance() {
    // when
    final var response =
        search(Map.of("processInstanceKey", String.valueOf(ordinaryProcessInstanceKey)));

    // then
    assertThat(response.get("items")).isEmpty();
  }

  @Test
  void shouldFilterByCaseKey() {
    // given
    final var caseKey =
        searchCases(Map.of("businessId", businessIdBob))
            .get("items")
            .get(0)
            .get("caseKey")
            .asText();

    // when
    final var response = searchCases(Map.of("caseKey", caseKey));

    // then
    assertThat(titles(response)).containsExactly("Loan for Bob");
  }

  @Test
  void shouldFilterByProcessInstanceKey() {
    // when
    final var response =
        searchCases(Map.of("processInstanceKey", String.valueOf(processInstanceKeyAlice)));

    // then
    assertThat(titles(response)).containsExactly("Loan for Alice");
    assertThat(response.get("items").get(0).get("processInstanceKey").asText())
        .isEqualTo(String.valueOf(processInstanceKeyAlice));
  }

  @Test
  void shouldFilterByBusinessId() {
    // when
    final var response = searchCases(Map.of("businessId", businessIdBob));

    // then
    assertThat(titles(response)).containsExactly("Loan for Bob");
    assertThat(response.get("items").get(0).get("businessId").asText()).isEqualTo(businessIdBob);
    assertThat(String.valueOf(processInstanceKeyBob))
        .isEqualTo(response.get("items").get(0).get("processInstanceKey").asText());
  }

  @Test
  void shouldFilterByTenantId() {
    // when
    final var response = searchCases(Map.of("tenantId", DEFAULT_TENANT_ID));

    // then
    assertThat(titles(response)).containsExactlyInAnyOrder("Loan for Alice", "Loan for Bob");
  }

  @Test
  void shouldFilterByTitleLike() {
    // when
    final var response = searchCases(Map.of("title", Map.of("$like", "Loan for A*")));

    // then
    assertThat(titles(response)).containsExactly("Loan for Alice");
  }

  @Test
  void shouldFilterByState() {
    // when
    final var active = searchCases(Map.of("state", "ACTIVE"));
    final var completed = searchCases(Map.of("state", "COMPLETED"));

    // then
    assertThat(active.get("items")).hasSize(2);
    assertThat(completed.get("items")).isEmpty();
  }

  @Test
  void shouldFilterByStage() {
    // when
    final var notStarted =
        searchCases(
            Map.of("stages", List.of(Map.of("elementId", STAGE_TWO, "state", "NOT_STARTED"))));
    final var completed =
        searchCases(
            Map.of("stages", List.of(Map.of("elementId", STAGE_TWO, "state", "COMPLETED"))));
    final var separateEntries =
        searchCases(
            Map.of(
                "stages", List.of(Map.of("elementId", STAGE_TWO), Map.of("elementId", "unknown"))));

    // then
    assertThat(notStarted.get("items")).hasSize(2);
    assertThat(completed.get("items")).isEmpty();
    assertThat(separateEntries.get("items")).isEmpty();
  }

  @Test
  void shouldSortByTitle() {
    // when
    final var ascending = searchCases(Map.of(), List.of(Map.of("field", "title", "order", "ASC")));
    final var descending =
        searchCases(Map.of(), List.of(Map.of("field", "title", "order", "DESC")));

    // then
    assertThat(titles(ascending)).containsExactly("Loan for Alice", "Loan for Bob");
    assertThat(titles(descending)).containsExactly("Loan for Bob", "Loan for Alice");
  }

  private static long startCase(final String title, final String businessId) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(caseProcessId)
        .latestVersion()
        .businessId(businessId)
        .variables(Map.of("caseTitle", title))
        .execute()
        .getProcessInstanceKey();
  }

  private static JsonNode searchCases(final Map<String, Object> filter) {
    return searchCases(filter, List.of());
  }

  private static JsonNode searchCases(
      final Map<String, Object> filter, final List<Map<String, String>> sort) {
    final var scopedFilter = new java.util.HashMap<>(filter);
    scopedFilter.put("processDefinitionId", caseProcessId);
    return sendRawSearchRequest(client, SEARCH_PATH, Map.of("filter", scopedFilter, "sort", sort));
  }

  private static JsonNode search(final Map<String, Object> filter) {
    return sendRawSearchRequest(client, SEARCH_PATH, Map.of("filter", filter));
  }

  private static List<String> titles(final JsonNode response) {
    return StreamSupport.stream(response.get("items").spliterator(), false)
        .map(item -> item.get("title").asText())
        .toList();
  }

  private static JsonNode stage(final JsonNode stages, final String elementId) {
    return StreamSupport.stream(stages.spliterator(), false)
        .filter(stage -> elementId.equals(stage.get("elementId").asText()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no stage " + elementId + " in " + stages));
  }
}
