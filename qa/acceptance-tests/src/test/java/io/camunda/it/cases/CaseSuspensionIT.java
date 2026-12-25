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
import static io.camunda.zeebe.test.util.Strings.newRandomValidBpmnId;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.response.Case;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.List;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseSuspensionIT {

  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";

  private static CamundaClient client;

  @Test
  void shouldSuspendTheCaseWithoutChangingItsStages() {
    // given
    final var processInstanceKey = startCaseWithActiveFirstStage();
    assertThat(searchActive(processInstanceKey)).hasSize(1);

    // when
    client.newSuspendProcessInstanceCommand(processInstanceKey).send().join();

    // then
    final var suspended =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.SUSPENDED);
              assertThat(c.getStages()).hasSize(2);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, suspended);
    assertThat(searchActive(processInstanceKey)).isEmpty();
  }

  @Test
  void shouldResumeTheCase() {
    // given
    final var processInstanceKey = startCaseWithActiveFirstStage();
    client.newSuspendProcessInstanceCommand(processInstanceKey).send().join();
    awaitCase(
        client, processInstanceKey, c -> assertThat(c.getState()).isEqualTo(CaseState.SUSPENDED));

    // when
    client.newResumeProcessInstanceCommand(processInstanceKey).send().join();

    // then
    final var resumed =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(c.getStages()).hasSize(2);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE);
            });
    assertGetMatchesSearch(client, resumed);
  }

  @Test
  void shouldTerminateASuspendedCaseWhenItsProcessInstanceIsCanceled() {
    // given
    final var processInstanceKey = startCaseWithActiveFirstStage();
    client.newSuspendProcessInstanceCommand(processInstanceKey).send().join();
    awaitCase(
        client, processInstanceKey, c -> assertThat(c.getState()).isEqualTo(CaseState.SUSPENDED));

    // when
    client.newCancelInstanceCommand(processInstanceKey).send().join();

    // then
    final var terminated =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.TERMINATED);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.TERMINATED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, terminated);
  }

  private static List<Case> searchActive(final long processInstanceKey) {
    return client
        .newCaseSearchRequest()
        .filter(f -> f.processInstanceKey(processInstanceKey).state(CaseState.ACTIVE))
        .send()
        .join()
        .items();
  }

  private static long startCaseWithActiveFirstStage() {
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
    final var key = startCase(client, processId, "Case suspension");
    awaitCase(
        client,
        key,
        c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));
    return key;
  }
}
