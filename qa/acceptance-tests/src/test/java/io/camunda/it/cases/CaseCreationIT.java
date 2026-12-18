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
import static io.camunda.it.cases.CaseTestHelper.completeJob;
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
import io.camunda.it.util.TestHelper;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.Map;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseCreationIT {

  private static CamundaClient client;

  @Test
  void shouldCreateACaseForAnInstanceOfACaseProcess() {
    // given
    final var processId = newRandomValidBpmnId();
    final var businessId = "BID-" + newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .name("Case process")
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                "stageOne", stageWithJob("Stage one", "stageOne-task", newRandomValidBpmnId()))
            .subProcess(
                "stageTwo", stageWithJob("Stage two", "stageTwo-task", newRandomValidBpmnId()))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");

    // when
    final var processInstanceKey = startCase(client, processId, "Case created", businessId);

    // then
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getProcessInstanceKey()).isEqualTo(processInstanceKey);
              assertThat(c.getProcessDefinitionId()).isEqualTo(processId);
              assertThat(c.getTenantId()).isEqualTo(TestHelper.DEFAULT_TENANT_ID);
              assertThat(c.getTitle()).isEqualTo("Case created");
              assertThat(c.getBusinessId()).isEqualTo(businessId);
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(c.getStages()).hasSize(2);
              final var stageOne = stage(c, "stageOne");
              assertThat(stageOne.getName()).isEqualTo("Stage one");
              assertThat(stageOne.getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stageOne.isStart()).isTrue();
              assertThat(stageOne.getNextStageIds()).containsExactly("stageTwo");
              assertThat(stageOne.isAlternative()).isFalse();
              final var stageTwo = stage(c, "stageTwo");
              assertThat(stageTwo.getName()).isEqualTo("Stage two");
              assertThat(stageTwo.getState()).isEqualTo(CaseStageState.NOT_STARTED);
              assertThat(stageTwo.isStart()).isFalse();
              assertThat(stageTwo.getNextStageIds()).isEmpty();
              assertThat(stageTwo.isAlternative()).isFalse();
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldFindTheCaseByABusinessIdAssignedLater() {
    // given
    final var processId = newRandomValidBpmnId();
    final var jobType = newRandomValidBpmnId();
    final var businessId = "BID-" + newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess("stage", stageWithJob("Stage", "task", jobType))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case without business id");
    awaitCase(client, processInstanceKey, c -> assertThat(c.getBusinessId()).isNull());

    // when
    client
        .newAssignProcessInstanceBusinessIdCommand(processInstanceKey)
        .businessId(businessId)
        .send()
        .join();

    // then
    Awaitility.await("case is searchable by the assigned business id")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(
                        client
                            .newCaseSearchRequest()
                            .filter(f -> f.businessId(businessId))
                            .send()
                            .join()
                            .items())
                    .singleElement()
                    .satisfies(
                        c -> assertThat(c.getProcessInstanceKey()).isEqualTo(processInstanceKey)));
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getBusinessId()).isNotNull();
              assertThat(c.getStages()).hasSize(1);
              assertThat(c.getStages().getFirst().getElementId()).isEqualTo("stage");
            });
    assertThat(client.newCaseGetRequest(searched.getCaseKey()).execute().getBusinessId())
        .isEqualTo(businessId);
  }

  @Test
  void shouldKeepTheTitleWhenTheTitleVariableChanges() {
    // given
    final var processId = newRandomValidBpmnId();
    final var jobType = newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess("stage", stageWithJob("Stage", "task", jobType))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case before");
    awaitCase(client, processInstanceKey, c -> assertThat(c.getTitle()).isEqualTo("Case before"));

    // when
    client
        .newSetVariablesCommand(processInstanceKey)
        .variables(Map.of("caseTitle", "Case after"))
        .send()
        .join();
    // without this wait the assertions below could run before the exporter saw the update
    TestHelper.waitUntilProcessInstanceHasVariable(
        client, processInstanceKey, "caseTitle", "\"Case after\"");

    // then
    // a later case event must carry the stored title, not a re-evaluated one
    client.newSuspendProcessInstanceCommand(processInstanceKey).send().join();
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.SUSPENDED);
              assertThat(c.getTitle()).isEqualTo("Case before");
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldNotCreateACaseForAChildOfACallActivity() {
    // given
    final var childId = newRandomValidBpmnId();
    final var parentId = newRandomValidBpmnId();
    final var jobType = newRandomValidBpmnId();
    final var child =
        Bpmn.createExecutableProcess(childId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .serviceTask("wait", t -> t.zeebeJobType(jobType))
            .endEvent()
            .done();
    final var parent =
        Bpmn.createExecutableProcess(parentId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .callActivity("call", c -> c.zeebeProcessId(childId))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, child, childId + ".bpmn");
    deployProcessAndWaitForIt(client, parent, parentId + ".bpmn");

    // when
    final var parentKey = startCase(client, parentId, "Case parent");
    completeJob(client, jobType);

    // then
    // the parent's completion is written after any case of the child would have been, so once it
    // is searchable the absence check below cannot pass just because the index is behind
    awaitCase(
        client,
        parentKey,
        c -> {
          assertThat(c.getProcessDefinitionId()).isEqualTo(parentId);
          assertThat(c.getState()).isEqualTo(CaseState.COMPLETED);
        });
    assertThat(
            client
                .newCaseSearchRequest()
                .filter(f -> f.processDefinitionId(childId))
                .send()
                .join()
                .items())
        .isEmpty();
  }
}
