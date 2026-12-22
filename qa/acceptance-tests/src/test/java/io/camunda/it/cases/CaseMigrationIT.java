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
import io.camunda.client.api.command.MigrationPlan;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.response.Case;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseMigrationIT {

  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";
  private static final String STAGE_THREE = "stageThree";

  private static CamundaClient client;

  @Test
  void shouldShowTheStagesOfTheTargetAfterMigration() {
    // given
    final var sourceId = newRandomValidBpmnId();
    final var targetId = newRandomValidBpmnId();

    // when
    final var before = startAndMigrate(sourceId, targetId);

    // then
    final var migrated =
        awaitCase(
            client,
            before.getProcessInstanceKey(),
            c -> {
              assertThat(c.getProcessDefinitionId()).isEqualTo(targetId);
              assertThat(c.getCaseKey()).isEqualTo(before.getCaseKey());
              assertThat(c.getTitle()).isEqualTo("Case migration");
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(c.getStages())
                  .as("the migrated case should come back with the target's stages")
                  .extracting("elementId")
                  .containsExactlyInAnyOrder(STAGE_ONE, STAGE_THREE);
              final var stageOne = stage(c, STAGE_ONE);
              assertThat(stageOne.getName()).isEqualTo("Stage one revised");
              assertThat(stageOne.getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stageOne.isStart()).isTrue();
              assertThat(stageOne.getNextStageIds()).containsExactly(STAGE_THREE);
              final var stageThree = stage(c, STAGE_THREE);
              assertThat(stageThree.getName()).isEqualTo("Stage three");
              assertThat(stageThree.getState()).isEqualTo(CaseStageState.NOT_STARTED);
              assertThat(stageThree.isStart()).isFalse();
              assertThat(stageThree.getNextStageIds()).isEmpty();
            });
    assertGetMatchesSearch(client, migrated);
  }

  @Test
  void shouldFindTheMigratedCaseByTheTargetDefinition() {
    // given
    final var sourceId = newRandomValidBpmnId();
    final var targetId = newRandomValidBpmnId();

    // when
    final var before = startAndMigrate(sourceId, targetId);

    // then
    final var migrated =
        awaitCase(
            client,
            before.getProcessInstanceKey(),
            c -> assertThat(c.getProcessDefinitionId()).isEqualTo(targetId));
    Awaitility.await("case is found by the target and no longer by the source definition")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              assertThat(
                      client
                          .newCaseSearchRequest()
                          .filter(f -> f.processDefinitionId(targetId))
                          .send()
                          .join()
                          .items())
                  .extracting(Case::getCaseKey)
                  .containsExactly(migrated.getCaseKey());
              assertThat(
                      client
                          .newCaseSearchRequest()
                          .filter(f -> f.processDefinitionId(sourceId))
                          .send()
                          .join()
                          .items())
                  .isEmpty();
            });
  }

  /** Starts a case on the source, migrates it and returns the case as it was before. */
  private static Case startAndMigrate(final String sourceId, final String targetId) {
    final var source =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                STAGE_ONE, stageWithJob("Stage one", "stageOne-task", newRandomValidBpmnId()))
            .subProcess(
                STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", newRandomValidBpmnId()))
            .endEvent()
            .done();
    final var target =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                STAGE_ONE,
                stageWithJob("Stage one revised", "stageOne-task", newRandomValidBpmnId()))
            .subProcess(
                STAGE_THREE, stageWithJob("Stage three", "stageThree-task", newRandomValidBpmnId()))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, source, sourceId + ".bpmn");
    final var targetKey =
        deployProcessAndWaitForIt(client, target, targetId + ".bpmn").getProcessDefinitionKey();
    final var processInstanceKey = startCase(client, sourceId, "Case migration");
    final var before =
        awaitCase(
            client,
            processInstanceKey,
            c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));

    client
        .newMigrateProcessInstanceCommand(processInstanceKey)
        .migrationPlan(
            MigrationPlan.newBuilder()
                .withTargetProcessDefinitionKey(targetKey)
                .addMappingInstruction(STAGE_ONE, STAGE_ONE)
                .addMappingInstruction("stageOne-task", "stageOne-task")
                .build())
        .send()
        .join();
    return before;
  }
}
