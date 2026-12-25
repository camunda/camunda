/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth;

import static io.camunda.client.api.search.enums.PermissionType.READ_PROCESS_INSTANCE;
import static io.camunda.client.api.search.enums.ResourceType.PROCESS_DEFINITION;
import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.qa.util.multidb.CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.MigrationPlan;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.response.CaseStage;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.SubProcessBuilder;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseMigrationAuthorizationIT {

  private static final String RUN_ID = UUID.randomUUID().toString().substring(0, 8);
  private static final String SOURCE_ID = "caseMigrationSource-" + RUN_ID;
  private static final String TARGET_ID = "caseMigrationTarget-" + RUN_ID;
  private static final String PASSWORD = "password";
  private static final String SOURCE_READER = "sourceReader";
  private static final String TARGET_READER = "targetReader";

  @MultiDbTestApplication
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker().withBasicAuth().withAuthorizationsEnabled();

  @UserDefinition
  private static final TestUser SOURCE_READER_USER =
      new TestUser(
          SOURCE_READER,
          PASSWORD,
          List.of(new Permissions(PROCESS_DEFINITION, READ_PROCESS_INSTANCE, List.of(SOURCE_ID))));

  @UserDefinition
  private static final TestUser TARGET_READER_USER =
      new TestUser(
          TARGET_READER,
          PASSWORD,
          List.of(new Permissions(PROCESS_DEFINITION, READ_PROCESS_INSTANCE, List.of(TARGET_ID))));

  private static long processInstanceKey;
  private static long caseKey;

  @BeforeAll
  static void setUp(@Authenticated final CamundaClient adminClient) {
    final var source =
        Bpmn.createExecutableProcess(SOURCE_ID)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                "stageOne", stageWithJob("Stage one", "stageOne-task", "sourceJobOne-" + RUN_ID))
            .subProcess(
                "stageTwo", stageWithJob("Stage two", "stageTwo-task", "sourceJobTwo-" + RUN_ID))
            .endEvent()
            .done();
    final var target =
        Bpmn.createExecutableProcess(TARGET_ID)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                "stageOne", stageWithJob("Stage one", "stageOne-task", "targetJobOne-" + RUN_ID))
            .subProcess(
                "stageThree",
                stageWithJob("Stage three", "stageThree-task", "targetJobThree-" + RUN_ID))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(adminClient, source, SOURCE_ID + ".bpmn");
    final var targetKey =
        deployProcessAndWaitForIt(adminClient, target, TARGET_ID + ".bpmn")
            .getProcessDefinitionKey();
    processInstanceKey =
        adminClient
            .newCreateInstanceCommand()
            .bpmnProcessId(SOURCE_ID)
            .latestVersion()
            .variables(Map.of("caseTitle", "Case migration authorization"))
            .execute()
            .getProcessInstanceKey();
    awaitCase(
        adminClient,
        c ->
            assertThat(c.getStages())
                .filteredOn(s -> "stageOne".equals(s.getElementId()))
                .extracting(CaseStage::getState)
                .containsExactly(CaseStageState.ACTIVE));

    adminClient
        .newMigrateProcessInstanceCommand(processInstanceKey)
        .migrationPlan(
            MigrationPlan.newBuilder()
                .withTargetProcessDefinitionKey(targetKey)
                .addMappingInstruction("stageOne", "stageOne")
                .addMappingInstruction("stageOne-task", "stageOne-task")
                .build())
        .send()
        .join();

    caseKey =
        awaitCase(
                adminClient,
                c -> {
                  assertThat(c.getProcessDefinitionId()).isEqualTo(TARGET_ID);
                  assertThat(c.getStages())
                      .extracting(CaseStage::getElementId)
                      .containsExactlyInAnyOrder("stageOne", "stageThree");
                  assertThat(c.getStages())
                      .filteredOn(s -> "stageOne".equals(s.getElementId()))
                      .extracting(CaseStage::getState)
                      .containsExactly(CaseStageState.ACTIVE);
                })
            .getCaseKey();
  }

  @Test
  void shouldReturnTheMigratedCaseToAUserWhoMayReadTheTarget(
      @Authenticated(TARGET_READER) final CamundaClient client) {
    // when
    final var items =
        client
            .newCaseSearchRequest()
            .filter(f -> f.processInstanceKey(processInstanceKey))
            .send()
            .join()
            .items();

    // then
    assertThat(items).hasSize(1);
    assertThat(items.getFirst().getStages())
        .as("the migrated case should come back with the target's stages")
        .extracting(CaseStage::getElementId)
        .containsExactlyInAnyOrder("stageOne", "stageThree");
    assertThat(client.newCaseGetRequest(caseKey).execute().getProcessDefinitionId())
        .isEqualTo(TARGET_ID);
  }

  @Test
  void shouldHideTheMigratedCaseFromAUserWhoMayOnlyReadTheSource(
      @Authenticated(SOURCE_READER) final CamundaClient client) {
    // when / then
    assertThat(
            client
                .newCaseSearchRequest()
                .filter(f -> f.processInstanceKey(processInstanceKey))
                .send()
                .join()
                .items())
        .isEmpty();
    assertThatExceptionOfType(ProblemException.class)
        .isThrownBy(() -> client.newCaseGetRequest(caseKey).execute())
        .satisfies(error -> assertThat(error.code()).isEqualTo(403));
  }

  private static Case awaitCase(final CamundaClient adminClient, final Consumer<Case> assertion) {
    final var found = new AtomicReference<Case>();
    Awaitility.await("case of the migrated process instance matches expectation")
        .atMost(TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  adminClient
                      .newCaseSearchRequest()
                      .filter(f -> f.processInstanceKey(processInstanceKey))
                      .send()
                      .join()
                      .items();
              assertThat(items).singleElement().satisfies(assertion);
              found.set(items.getFirst());
            });
    return found.get();
  }

  private static Consumer<SubProcessBuilder> stageWithJob(
      final String name, final String taskId, final String jobType) {
    return stage ->
        stage
            .name(name)
            .zeebeStage()
            .embeddedSubProcess()
            .startEvent()
            .serviceTask(taskId, t -> t.zeebeJobType(jobType))
            .endEvent();
  }
}
