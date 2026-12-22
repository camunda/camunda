/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.cases;

import static io.camunda.it.cases.CaseTestHelper.awaitCase;
import static io.camunda.it.cases.CaseTestHelper.completeJob;
import static io.camunda.it.cases.CaseTestHelper.stage;
import static io.camunda.it.cases.CaseTestHelper.stageWithJob;
import static io.camunda.it.cases.CaseTestHelper.startCase;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.filter.CaseFilter;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.sort.CaseSort;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@MultiDbTest
class CaseSearchIT {

  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";

  private static final int MAX_PAGE_REQUESTS = 5;
  private static final String ACTIVE_TITLE = "Case 4 active";
  private static final String SUSPENDED_TITLE = "Case 3 suspended";
  private static final String COMPLETED_TITLE = "Case 1 completed";
  private static final String TERMINATED_TITLE = "Case 2 terminated";
  private static final String NO_BUSINESS_ID_TITLE = "Case 5 without business id";

  private static CamundaClient client;

  private static String defA;
  private static String defB;
  private static String defC;
  private static String activeBusinessId;
  private static String terminatedBusinessId;
  private static Case activeCase;
  private static Case suspendedCase;
  private static Case completedCase;
  private static Case terminatedCase;
  private static Case noBusinessIdCase;

  @BeforeAll
  static void setUp() {
    final var runId = UUID.randomUUID().toString().substring(0, 8);
    defA = "caseSearchA-" + runId;
    defB = "caseSearchB-" + runId;
    defC = "caseSearchC-" + runId;
    activeBusinessId = "BID-" + runId + "-1";
    final var suspendedBusinessId = "BID-" + runId + "-2";
    terminatedBusinessId = "BID-" + runId + "-3";
    final var completedBusinessId = "BID-" + runId + "-4";
    final var jobOneB = "caseSearchB-one-" + runId;
    final var jobTwoB = "caseSearchB-two-" + runId;

    deploy(defA, "caseSearchA-one-" + runId, "caseSearchA-two-" + runId);
    deploy(defB, jobOneB, jobTwoB);
    deploy(defC, "caseSearchC-one-" + runId, "caseSearchC-two-" + runId);

    // the creation order deliberately differs from the order of titles and business ids, so a
    // sort mapped to the wrong column cannot pass
    final var suspendedKey = startCase(client, defA, SUSPENDED_TITLE, suspendedBusinessId);
    final var completedKey = startCase(client, defB, COMPLETED_TITLE, completedBusinessId);
    final var activeKey = startCase(client, defA, ACTIVE_TITLE, activeBusinessId);
    final var terminatedKey = startCase(client, defB, TERMINATED_TITLE, terminatedBusinessId);
    final var noBusinessIdKey = startCase(client, defC, NO_BUSINESS_ID_TITLE);

    for (final var key :
        List.of(suspendedKey, completedKey, activeKey, terminatedKey, noBusinessIdKey)) {
      awaitCase(
          client,
          key,
          c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));
    }

    client.newSuspendProcessInstanceCommand(suspendedKey).send().join();
    // once canceled, the only active job of definition B belongs to the case that is completed
    // below
    client.newCancelInstanceCommand(terminatedKey).send().join();
    completeJob(client, jobOneB);
    completeJob(client, jobTwoB);

    activeCase =
        awaitCase(client, activeKey, c -> assertThat(c.getState()).isEqualTo(CaseState.ACTIVE));
    suspendedCase =
        awaitCase(
            client, suspendedKey, c -> assertThat(c.getState()).isEqualTo(CaseState.SUSPENDED));
    completedCase =
        awaitCase(
            client,
            completedKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.COMPLETED);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.COMPLETED);
            });
    terminatedCase =
        awaitCase(
            client,
            terminatedKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.TERMINATED);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.TERMINATED);
            });
    noBusinessIdCase =
        awaitCase(
            client, noBusinessIdKey, c -> assertThat(c.getState()).isEqualTo(CaseState.ACTIVE));
  }

  static Stream<Arguments> states() {
    return Stream.of(
        Arguments.of(CaseState.ACTIVE, ACTIVE_TITLE),
        Arguments.of(CaseState.SUSPENDED, SUSPENDED_TITLE),
        Arguments.of(CaseState.COMPLETED, COMPLETED_TITLE),
        Arguments.of(CaseState.TERMINATED, TERMINATED_TITLE));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("states")
  void shouldFilterByState(final CaseState state, final String expectedTitle) {
    // when
    final var cases = search(f -> f.state(state));

    // then
    assertThat(titles(cases)).containsExactly(expectedTitle);
  }

  static Stream<Arguments> stageStates() {
    return Stream.of(
        Arguments.of(STAGE_ONE, CaseStageState.ACTIVE, List.of(ACTIVE_TITLE, SUSPENDED_TITLE)),
        Arguments.of(STAGE_ONE, CaseStageState.COMPLETED, List.of(COMPLETED_TITLE)),
        Arguments.of(STAGE_ONE, CaseStageState.TERMINATED, List.of(TERMINATED_TITLE)),
        Arguments.of(
            STAGE_TWO,
            CaseStageState.NOT_STARTED,
            List.of(ACTIVE_TITLE, SUSPENDED_TITLE, TERMINATED_TITLE)),
        Arguments.of(STAGE_TWO, CaseStageState.COMPLETED, List.of(COMPLETED_TITLE)));
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("stageStates")
  void shouldFilterByStageState(
      final String elementId, final CaseStageState state, final List<String> expectedTitles) {
    // when
    final var cases = search(f -> f.stages(List.of(s -> s.elementId(elementId).state(state))));

    // then
    assertThat(titles(cases)).containsExactlyInAnyOrderElementsOf(expectedTitles);
  }

  @Test
  void shouldFilterWithTheInOperator() {
    // when
    final var byBusinessId =
        search(f -> f.businessId(b -> b.in(activeBusinessId, terminatedBusinessId)));
    final var byState = search(f -> f.state(s -> s.in(CaseState.ACTIVE, CaseState.SUSPENDED)));
    final var byKey =
        search(f -> f.caseKey(k -> k.in(activeCase.getCaseKey(), terminatedCase.getCaseKey())));
    final var byStageState =
        search(
            f ->
                f.stages(
                    List.of(
                        s ->
                            s.state(
                                st ->
                                    st.in(CaseStageState.COMPLETED, CaseStageState.TERMINATED)))));

    // then
    assertThat(titles(byBusinessId)).containsExactlyInAnyOrder(ACTIVE_TITLE, TERMINATED_TITLE);
    assertThat(titles(byState)).containsExactlyInAnyOrder(ACTIVE_TITLE, SUSPENDED_TITLE);
    assertThat(titles(byKey)).containsExactlyInAnyOrder(ACTIVE_TITLE, TERMINATED_TITLE);
    assertThat(titles(byStageState)).containsExactlyInAnyOrder(COMPLETED_TITLE, TERMINATED_TITLE);
  }

  @Test
  void shouldFilterWithTheNotEqualsOperator() {
    // when
    final var byState = search(f -> f.state(s -> s.neq(CaseState.ACTIVE)));
    final var byBusinessId = search(f -> f.businessId(b -> b.neq(activeBusinessId)));

    // then
    assertThat(titles(byState))
        .containsExactlyInAnyOrder(SUSPENDED_TITLE, COMPLETED_TITLE, TERMINATED_TITLE);
    assertThat(titles(byBusinessId))
        .containsExactlyInAnyOrder(SUSPENDED_TITLE, COMPLETED_TITLE, TERMINATED_TITLE);
  }

  @Test
  void shouldFilterWithTheNotInOperator() {
    // when
    final var cases = search(f -> f.caseKey(k -> k.notIn(activeCase.getCaseKey())));

    // then
    assertThat(titles(cases))
        .containsExactlyInAnyOrder(SUSPENDED_TITLE, COMPLETED_TITLE, TERMINATED_TITLE);
  }

  @Test
  void shouldFilterByTheExistenceOfABusinessId() {
    // when
    final var without =
        searchDefinitions(f -> f.businessId(b -> b.exists(false)), defA, defB, defC);
    final var with = searchDefinitions(f -> f.businessId(b -> b.exists(true)), defA, defB, defC);

    // then
    assertThat(titles(without)).containsExactly(NO_BUSINESS_ID_TITLE);
    assertThat(titles(with))
        .containsExactlyInAnyOrder(
            ACTIVE_TITLE, SUSPENDED_TITLE, COMPLETED_TITLE, TERMINATED_TITLE);
    assertThat(noBusinessIdCase.getBusinessId()).isNull();
  }

  static Stream<Arguments> sorts() {
    return Stream.of(
        sortArguments("caseKey", CaseSort::caseKey, Comparator.comparing(Case::getCaseKey)),
        sortArguments(
            "processInstanceKey",
            CaseSort::processInstanceKey,
            Comparator.comparing(Case::getProcessInstanceKey)),
        sortArguments(
            "processDefinitionId",
            CaseSort::processDefinitionId,
            Comparator.comparing(Case::getProcessDefinitionId)),
        sortArguments(
            "businessId", CaseSort::businessId, Comparator.comparing(Case::getBusinessId)),
        sortArguments("title", CaseSort::title, Comparator.comparing(Case::getTitle)),
        // the stores sort the name of the state, a Java enum would sort by ordinal
        sortArguments("state", CaseSort::state, Comparator.comparing(c -> c.getState().name())));
  }

  private static Arguments sortArguments(
      final String field,
      final Function<CaseSort, CaseSort> sortField,
      final Comparator<Case> comparator) {
    return Arguments.of(field, sortField, comparator);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sorts")
  void shouldSortBy(
      final String field,
      final Function<CaseSort, CaseSort> sortField,
      final Comparator<Case> comparator) {
    // when
    final var ascending = search(f -> {}, s -> sortField.apply(s).asc());
    final var descending = search(f -> {}, s -> sortField.apply(s).desc());

    // then
    assertThat(ascending).hasSize(4).isSortedAccordingTo(comparator);
    assertThat(descending).hasSize(4).isSortedAccordingTo(comparator.reversed());
  }

  @Test
  void shouldAttachTheStagesToEveryCaseOfEveryPage() {
    // when
    final var pages = new ArrayList<List<Case>>();
    Long totalItems = null;
    String endCursor = null;
    for (int request = 1; ; request++) {
      assertThat(request)
          .as("paging should reach the last page within %d requests", MAX_PAGE_REQUESTS)
          .isLessThanOrEqualTo(MAX_PAGE_REQUESTS);
      final var cursor = endCursor;
      final var response =
          client
              .newCaseSearchRequest()
              .filter(f -> f.processDefinitionId(p -> p.in(defA, defB)))
              .sort(s -> s.caseKey().asc())
              .page(
                  p -> {
                    p.limit(2);
                    if (cursor != null) {
                      p.after(cursor);
                    }
                  })
              .send()
              .join();
      if (totalItems == null) {
        totalItems = response.page().totalItems();
      }
      if (response.items().isEmpty()) {
        break;
      }
      pages.add(response.items());
      endCursor = response.page().endCursor();
    }

    // then
    assertThat(totalItems).isEqualTo(4);
    assertThat(pages).hasSize(2).allSatisfy(page -> assertThat(page).hasSize(2));
    final var all = pages.stream().flatMap(List::stream).toList();
    assertThat(new HashSet<>(all.stream().map(Case::getCaseKey).toList())).hasSize(4);
    assertThat(all)
        .usingRecursiveFieldByFieldElementComparator()
        .containsExactlyInAnyOrder(activeCase, suspendedCase, completedCase, terminatedCase);
  }

  private static List<Case> search(final Consumer<CaseFilter> filter) {
    return search(filter, s -> {});
  }

  private static List<Case> search(
      final Consumer<CaseFilter> filter, final Consumer<CaseSort> sort) {
    return client
        .newCaseSearchRequest()
        .filter(f -> filter.accept(f.processDefinitionId(p -> p.in(defA, defB))))
        .sort(sort)
        .send()
        .join()
        .items();
  }

  private static List<Case> searchDefinitions(
      final Consumer<CaseFilter> filter, final String... definitions) {
    return client
        .newCaseSearchRequest()
        .filter(f -> filter.accept(f.processDefinitionId(p -> p.in(definitions))))
        .send()
        .join()
        .items();
  }

  private static List<String> titles(final List<Case> cases) {
    return cases.stream().map(Case::getTitle).toList();
  }

  private static void deploy(final String processId, final String jobOne, final String jobTwo) {
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(STAGE_ONE, stageWithJob("Stage one", "stageOne-task", jobOne))
            .subProcess(STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", jobTwo))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
  }
}
