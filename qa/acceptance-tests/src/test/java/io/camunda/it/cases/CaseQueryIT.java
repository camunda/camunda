/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.cases;

import static io.camunda.it.cases.CaseTestHelper.stage;
import static io.camunda.it.cases.CaseTestHelper.startCase;
import static io.camunda.it.util.TestHelper.DEFAULT_TENANT_ID;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.filter.CaseFilter;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.client.api.search.sort.CaseSort;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseQueryIT {

  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";
  private static final String ALTERNATIVE = "withdrawn";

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

    final var builder = Bpmn.createExecutableProcess(caseProcessId).zeebeCase("=caseTitle");
    builder.eventSubProcess(
        ALTERNATIVE,
        e ->
            e.name("Withdrawn")
                .zeebeStage(true)
                .startEvent()
                .interrupting(true)
                .signal("withdraw-" + runId)
                .endEvent());
    final var caseProcess =
        builder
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

    processInstanceKeyAlice = startCase(client, caseProcessId, "Loan for Alice", businessIdAlice);
    processInstanceKeyBob = startCase(client, caseProcessId, "Loan for Bob", businessIdBob);
    ordinaryProcessInstanceKey =
        startProcessInstance(client, ordinaryProcessId).getProcessInstanceKey();

    Awaitility.await("both cases and their stages should be searchable, with stage one active")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  client
                      .newCaseSearchRequest()
                      .filter(f -> f.processDefinitionId(caseProcessId))
                      .send()
                      .join()
                      .items();
              assertThat(items).hasSize(2);
              items.forEach(
                  item -> {
                    assertThat(item.getStages()).hasSize(3);
                    assertThat(stage(item, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE);
                  });
            });
  }

  @Test
  void shouldReturnCasesWithTheirStages() {
    // when
    final var response = searchCases(f -> {});

    // then
    assertThat(response.items()).hasSize(2);
    for (final Case item : response.items()) {
      assertThat(item.getProcessDefinitionId()).isEqualTo(caseProcessId);
      assertThat(item.getTenantId()).isEqualTo(DEFAULT_TENANT_ID);
      assertThat(item.getState()).isEqualTo(CaseState.ACTIVE);

      assertThat(item.getStages()).hasSize(3);
      final var stageOne = stage(item, STAGE_ONE);
      final var stageTwo = stage(item, STAGE_TWO);
      assertThat(stageOne.getName()).isEqualTo("Stage one");
      assertThat(stageTwo.getName()).isEqualTo("Stage two");
      assertThat(stageOne.isAlternative()).isFalse();
      assertThat(stageTwo.isAlternative()).isFalse();
      assertThat(stageOne.getState()).isEqualTo(CaseStageState.ACTIVE);
      assertThat(stageTwo.getState()).isEqualTo(CaseStageState.NOT_STARTED);

      assertThat(stageOne.isStart()).isTrue();
      assertThat(stageOne.getNextStageIds()).containsExactly(STAGE_TWO);
      assertThat(stageTwo.isStart()).isFalse();
      assertThat(stageTwo.getNextStageIds()).isEmpty();

      final var withdrawn = stage(item, ALTERNATIVE);
      assertThat(withdrawn.getName()).isEqualTo("Withdrawn");
      assertThat(withdrawn.isAlternative()).isTrue();
      assertThat(withdrawn.isStart()).isFalse();
      assertThat(withdrawn.getNextStageIds()).isEmpty();
      assertThat(withdrawn.getState()).isEqualTo(CaseStageState.NOT_STARTED);
    }
    assertThat(titles(response)).containsExactlyInAnyOrder("Loan for Alice", "Loan for Bob");
  }

  @Test
  void shouldNotReturnCaseForOrdinaryProcessInstance() {
    // when
    final var response =
        client
            .newCaseSearchRequest()
            .filter(f -> f.processInstanceKey(ordinaryProcessInstanceKey))
            .send()
            .join();

    // then
    assertThat(response.items()).isEmpty();
  }

  @Test
  void shouldGetOnlyTheRequestedCaseWithItsStages() {
    // given
    final var cases = searchCases(f -> {}).items();
    assertThat(cases)
        .extracting(Case::getBusinessId)
        .containsExactlyInAnyOrder(businessIdAlice, businessIdBob);

    for (final var expected : cases) {
      // when
      final var actual = client.newCaseGetRequest(expected.getCaseKey()).execute();

      // then
      assertThat(actual).usingRecursiveComparison().ignoringCollectionOrder().isEqualTo(expected);
    }
  }

  @Test
  void shouldReturnNotFoundWhenGettingAnOrdinaryProcessInstanceAsACase() {
    // when / then
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(ordinaryProcessInstanceKey).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(404));
  }

  @Test
  void shouldReturnNotFoundForUnknownCaseKey() {
    // when / then
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(Long.MAX_VALUE).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(404));
  }

  @Test
  void shouldFilterByCaseKey() {
    // given
    final var caseKey = searchCases(f -> f.businessId(businessIdBob)).items().get(0).getCaseKey();

    // when
    final var response = searchCases(f -> f.caseKey(caseKey));

    // then
    assertThat(titles(response)).containsExactly("Loan for Bob");
  }

  @Test
  void shouldFilterByProcessInstanceKey() {
    // when
    final var response = searchCases(f -> f.processInstanceKey(processInstanceKeyAlice));

    // then
    assertThat(titles(response)).containsExactly("Loan for Alice");
    assertThat(response.items().get(0).getProcessInstanceKey()).isEqualTo(processInstanceKeyAlice);
  }

  @Test
  void shouldFilterByBusinessId() {
    // when
    final var response = searchCases(f -> f.businessId(businessIdBob));

    // then
    assertThat(titles(response)).containsExactly("Loan for Bob");
    assertThat(response.items().get(0).getBusinessId()).isEqualTo(businessIdBob);
    assertThat(response.items().get(0).getProcessInstanceKey()).isEqualTo(processInstanceKeyBob);
  }

  @Test
  void shouldFilterByTenantId() {
    // when
    final var response = searchCases(f -> f.tenantId(DEFAULT_TENANT_ID));

    // then
    assertThat(titles(response)).containsExactlyInAnyOrder("Loan for Alice", "Loan for Bob");
  }

  @Test
  void shouldFilterByTitleLike() {
    // when
    final var response = searchCases(f -> f.title(t -> t.like("Loan for A*")));

    // then
    assertThat(titles(response)).containsExactly("Loan for Alice");
  }

  @Test
  void shouldFilterByState() {
    // when
    final var active = searchCases(f -> f.state(CaseState.ACTIVE));
    final var completed = searchCases(f -> f.state(CaseState.COMPLETED));

    // then
    assertThat(active.items()).hasSize(2);
    assertThat(completed.items()).isEmpty();
  }

  @Test
  void shouldFilterByStage() {
    // when
    final var notStarted =
        searchCases(
            f -> f.stages(List.of(s -> s.elementId(STAGE_TWO).state(CaseStageState.NOT_STARTED))));
    final var completed =
        searchCases(
            f -> f.stages(List.of(s -> s.elementId(STAGE_TWO).state(CaseStageState.COMPLETED))));
    final var separateEntries =
        searchCases(
            f -> f.stages(List.of(s -> s.elementId(STAGE_TWO), s -> s.elementId("unknown"))));

    // then
    assertThat(notStarted.items()).hasSize(2);
    assertThat(completed.items()).isEmpty();
    assertThat(separateEntries.items()).isEmpty();
  }

  @Test
  void shouldNotMatchAStageFilterWhoseFieldsMatchDifferentStages() {
    // when
    final var mismatched =
        searchCases(
            f -> f.stages(List.of(s -> s.elementId(STAGE_TWO).state(CaseStageState.ACTIVE))));
    final var matching =
        searchCases(
            f -> f.stages(List.of(s -> s.elementId(STAGE_ONE).state(CaseStageState.ACTIVE))));

    // then
    assertThat(mismatched.items()).isEmpty();
    assertThat(matching.items()).hasSize(2);
  }

  @Test
  void shouldSortByTitle() {
    // when
    final var ascending = searchCases(f -> {}, s -> s.title().asc());
    final var descending = searchCases(f -> {}, s -> s.title().desc());

    // then
    assertThat(titles(ascending)).containsExactly("Loan for Alice", "Loan for Bob");
    assertThat(titles(descending)).containsExactly("Loan for Bob", "Loan for Alice");
  }

  private static SearchResponse<Case> searchCases(final Consumer<CaseFilter> filter) {
    return searchCases(filter, s -> {});
  }

  private static SearchResponse<Case> searchCases(
      final Consumer<CaseFilter> filter, final Consumer<CaseSort> sort) {
    return client
        .newCaseSearchRequest()
        .filter(f -> filter.accept(f.processDefinitionId(caseProcessId)))
        .sort(sort)
        .send()
        .join();
  }

  private static List<String> titles(final SearchResponse<Case> response) {
    return response.items().stream().map(Case::getTitle).toList();
  }
}
