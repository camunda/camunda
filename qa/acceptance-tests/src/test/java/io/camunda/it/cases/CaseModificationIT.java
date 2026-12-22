/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.cases;

import static io.camunda.it.cases.CaseTestHelper.assertGetMatchesSearch;
import static io.camunda.it.cases.CaseTestHelper.awaitCase;
import static io.camunda.it.cases.CaseTestHelper.stage;
import static io.camunda.it.cases.CaseTestHelper.stageWithJob;
import static io.camunda.it.cases.CaseTestHelper.startCase;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static io.camunda.zeebe.test.util.Strings.newRandomValidBpmnId;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseModificationIT {

  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";

  private static CamundaClient client;

  @Test
  void shouldMoveTheCaseToTheStageAModificationJumpsTo() {
    // given
    final var processId = newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                STAGE_ONE, stageWithJob("Stage one", "stageOne-task", newRandomValidBpmnId()))
            .subProcess(
                STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", newRandomValidBpmnId()))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case modification");
    awaitCase(
        client,
        processInstanceKey,
        c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));

    // when
    client
        .newModifyProcessInstanceCommand(processInstanceKey)
        .activateElement("stageTwo-task")
        .and()
        .terminateElements(STAGE_ONE)
        .send()
        .join();

    // then
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.TERMINATED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.ACTIVE);
            });
    assertGetMatchesSearch(client, searched);
    assertStageFilterMatches(processInstanceKey, STAGE_ONE, CaseStageState.TERMINATED);
    assertStageFilterMatches(processInstanceKey, STAGE_TWO, CaseStageState.ACTIVE);
  }

  private static void assertStageFilterMatches(
      final long processInstanceKey, final String elementId, final CaseStageState state) {
    Awaitility.await("case matches stage filter " + elementId + " " + state)
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(
                        client
                            .newCaseSearchRequest()
                            .filter(
                                f ->
                                    f.processInstanceKey(processInstanceKey)
                                        .stages(List.of(s -> s.elementId(elementId).state(state))))
                            .send()
                            .join()
                            .items())
                    .singleElement()
                    .satisfies(
                        c -> assertThat(c.getProcessInstanceKey()).isEqualTo(processInstanceKey)));
  }
}
