/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.response.Variable;
import io.camunda.qa.util.compatibility.CompatibilityTest;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.test.util.Strings;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@MultiDbTest
@CompatibilityTest
class ElementInstanceEffectiveVariableSearchIT {

  private static CamundaClient camundaClient;

  private static long processInstanceKey;
  private static long subProcessKey;
  private static long waitElementInstanceKey;

  /**
   * Deploys and starts this process, which stays active while the tests query it:
   *
   * <pre>
   * process:        city = "Munich", zip = "80331"
   * └─ sub-process: city = "Berlin" (input mapping overrides), subOnly = "sub"
   *    └─ service task "wait" (no worker, keeps both scopes active)
   * </pre>
   */
  @BeforeAll
  static void beforeAll() {
    final var processId = Strings.newRandomValidBpmnId();
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .subProcess(
                "sub",
                s ->
                    s.zeebeInputExpression("\"Berlin\"", "city")
                        .zeebeInputExpression("\"sub\"", "subOnly")
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("wait", t -> t.zeebeJobType("wait"))
                        .endEvent())
            .endEvent()
            .done(),
        processId + ".bpmn");

    processInstanceKey =
        camundaClient
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .variables(Map.of("city", "Munich", "zip", "80331"))
            .execute()
            .getProcessInstanceKey();

    Awaitility.await("should export the element instances and variables of the process instance")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              assertThat(
                      camundaClient
                          .newVariableSearchRequest()
                          .filter(f -> f.processInstanceKey(processInstanceKey))
                          .execute()
                          .items())
                  .hasSize(4);
              subProcessKey = elementInstanceKey(processInstanceKey, "sub");
              waitElementInstanceKey = elementInstanceKey(processInstanceKey, "wait");
            });
  }

  @Test
  void shouldReturnTheInnermostValueOfEachVariable() {
    // when
    final var result =
        camundaClient
            .newElementInstanceEffectiveVariableSearchRequest(waitElementInstanceKey)
            .sort(s -> s.name().asc())
            .execute();

    // then
    assertThat(result.page().totalItems()).isEqualTo(3);
    assertThat(result.items())
        .extracting(Variable::getName, Variable::getValue, Variable::getScopeKey)
        .containsExactly(
            tuple("city", "\"Berlin\"", subProcessKey),
            tuple("subOnly", "\"sub\"", subProcessKey),
            tuple("zip", "\"80331\"", processInstanceKey));
  }

  @Test
  void shouldReturnTheVariablesOfTheEnclosingScopes() {
    // when - the sub-process sees its own variables and those of the process instance
    final var result =
        camundaClient
            .newElementInstanceEffectiveVariableSearchRequest(subProcessKey)
            .sort(s -> s.name().asc())
            .execute();

    // then
    assertThat(result.items())
        .extracting(Variable::getName, Variable::getValue)
        .containsExactly(
            tuple("city", "\"Berlin\""), tuple("subOnly", "\"sub\""), tuple("zip", "\"80331\""));
  }

  @Test
  void shouldFilterByName() {
    // when
    final var result =
        camundaClient
            .newElementInstanceEffectiveVariableSearchRequest(waitElementInstanceKey)
            .filter(f -> f.name("city"))
            .execute();

    // then
    assertThat(result.items())
        .extracting(Variable::getName, Variable::getValue)
        .containsExactly(tuple("city", "\"Berlin\""));
  }

  @Test
  void shouldSortDescendingAndPageTheEffectiveVariables() {
    // when - the store sorts, the overridden city is dropped, then the page is cut
    final var result =
        camundaClient
            .newElementInstanceEffectiveVariableSearchRequest(waitElementInstanceKey)
            .sort(s -> s.name().desc())
            .page(p -> p.from(0).limit(1))
            .execute();

    // then - the total counts the three effective variables (city, subOnly, zip), not the four
    // stored ones; the page holds zip, the lexicographically greatest name and so the first one in
    // descending order, where an ascending sort would put city first
    assertThat(result.page().totalItems()).isEqualTo(3);
    assertThat(result.items())
        .extracting(Variable::getName, Variable::getValue)
        .containsExactly(tuple("zip", "\"80331\""));
  }

  @Test
  void shouldPageTheEffectiveVariablesFromAnOffset() {
    // when
    final var result =
        camundaClient
            .newElementInstanceEffectiveVariableSearchRequest(waitElementInstanceKey)
            .sort(s -> s.name().asc())
            .page(p -> p.from(1).limit(1))
            .execute();

    // then - the offset skips the effective city only; paging the four stored rows instead would
    // land on the second stored city
    assertThat(result.page().totalItems()).isEqualTo(3);
    assertThat(result.items())
        .extracting(Variable::getName, Variable::getValue)
        .containsExactly(tuple("subOnly", "\"sub\""));
  }

  @Test
  void shouldReturnNotFoundForAnUnknownElementInstance() {
    // when
    final var exception =
        (ProblemException)
            assertThatThrownBy(
                    () ->
                        camundaClient
                            .newElementInstanceEffectiveVariableSearchRequest(1234567890L)
                            .execute())
                .isInstanceOf(ProblemException.class)
                .actual();

    // then
    assertThat(exception.details().getStatus()).isEqualTo(404);
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return camundaClient
        .newElementInstanceSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).elementId(elementId))
        .execute()
        .items()
        .getFirst()
        .getElementInstanceKey();
  }
}
