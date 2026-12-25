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
import static io.camunda.zeebe.test.util.Strings.newRandomValidBpmnId;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MultiDbTest
class CaseLifecycleIT {

  private static final String STAGE_ONE = "stageOne";
  private static final String STAGE_TWO = "stageTwo";
  private static final String WITHDRAWN = "withdrawn";

  private static CamundaClient client;

  @Test
  void shouldCompleteTheCaseWhenItsProcessInstanceCompletes() {
    // given
    final var deployed = startAndAwaitFirstStage();

    // when
    completeJob(client, deployed.jobOne());
    completeJob(client, deployed.reviewJob());
    completeJob(client, deployed.jobTwo());

    // then
    final var searched =
        awaitCase(
            client,
            deployed.processInstanceKey(),
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.COMPLETED);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, WITHDRAWN).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldTerminateTheCaseAndItsActiveStageWhenItsProcessInstanceIsCanceled() {
    // given
    final var deployed = startAndAwaitFirstStage();

    // when
    client.newCancelInstanceCommand(deployed.processInstanceKey()).send().join();

    // then
    final var searched =
        awaitCase(
            client,
            deployed.processInstanceKey(),
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.TERMINATED);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.TERMINATED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
              assertThat(stage(c, WITHDRAWN).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldCompleteTheCaseWhenTheAlternativeStageCompletes() {
    // given
    final var deployed = startAndAwaitFirstStage();

    // when
    client.newBroadcastSignalCommand().signalName(deployed.signal()).send().join();

    // then
    final var withdrawn =
        awaitCase(
            client,
            deployed.processInstanceKey(),
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(stage(c, WITHDRAWN).getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.TERMINATED);
            });
    assertGetMatchesSearch(client, withdrawn);

    // when
    completeJob(client, deployed.withdrawnJob());

    // then
    final var completed =
        awaitCase(
            client,
            deployed.processInstanceKey(),
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.COMPLETED);
              assertThat(stage(c, WITHDRAWN).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.TERMINATED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, completed);
  }

  @Test
  void shouldTerminateAStageThatAStageDoneBoundaryEventInterrupts() {
    // given
    final var processId = newRandomValidBpmnId();
    final var jobOne = newRandomValidBpmnId();
    final var jobTwo = newRandomValidBpmnId();
    final var messageName = newRandomValidBpmnId();
    final var correlationKey = newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(STAGE_ONE, stageWithJob("Stage one", "stageOne-task", jobOne))
            .subProcess(STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", jobTwo))
            .endEvent()
            .moveToActivity(STAGE_ONE)
            .boundaryEvent(
                "stageOneDone",
                b ->
                    b.name("Stage done")
                        .cancelActivity(true)
                        .message(
                            m ->
                                m.name(messageName)
                                    .zeebeCorrelationKeyExpression("=\"" + correlationKey + "\"")))
            .connectTo(STAGE_TWO)
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case stage done");
    awaitCase(
        client,
        processInstanceKey,
        c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));

    // when
    client
        .newPublishMessageCommand()
        .messageName(messageName)
        .correlationKey(correlationKey)
        .timeToLive(Duration.ofMinutes(1))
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
              assertThat(stage(c, STAGE_ONE).getNextStageIds()).containsExactly(STAGE_TWO);
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldActivateAndCompleteAnAdHocStage() {
    // given
    final var processId = newRandomValidBpmnId();
    final var adHocJob = newRandomValidBpmnId();
    final var jobTwo = newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .adHocSubProcess(
                "stage",
                a -> {
                  a.name("Ad-hoc stage");
                  a.zeebeStage();
                  a.zeebeActiveElementsCollectionExpression("activateElements");
                  a.serviceTask("task", t -> t.zeebeJobType(adHocJob));
                })
            .subProcess(STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", jobTwo))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");

    // when
    final var processInstanceKey =
        client
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .variables(Map.of("caseTitle", "Case ad hoc", "activateElements", List.of("task")))
            .execute()
            .getProcessInstanceKey();

    // then
    final var active =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(stage(c, "stage").getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage(c, "stage").getName()).isEqualTo("Ad-hoc stage");
            });
    assertGetMatchesSearch(client, active);

    // when
    completeJob(client, adHocJob);

    // then
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(stage(c, "stage").getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.ACTIVE);
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldCompleteAStageThatATerminateEndEventEnds() {
    // given
    final var processId = newRandomValidBpmnId();
    final var jobTask = newRandomValidBpmnId();
    final var jobOther = newRandomValidBpmnId();
    final var jobTwo = newRandomValidBpmnId();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                STAGE_ONE,
                stage -> {
                  final var fork =
                      stage
                          .name("Stage one")
                          .zeebeStage()
                          .embeddedSubProcess()
                          .startEvent()
                          .parallelGateway("fork");
                  fork.serviceTask("task", t -> t.zeebeJobType(jobTask))
                      .endEvent("terminate", end -> end.terminate());
                  fork.moveToNode("fork")
                      .serviceTask("other", t -> t.zeebeJobType(jobOther))
                      .endEvent();
                })
            .subProcess(STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", jobTwo))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case terminate end");
    awaitCase(
        client,
        processInstanceKey,
        c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));

    // when
    completeJob(client, jobTask);

    // then
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.ACTIVE);
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldActivateAStageAgainWhenALoopReentersIt() {
    // given
    final var processId = newRandomValidBpmnId();
    final var jobOne = newRandomValidBpmnId();
    final var reviewJob = newRandomValidBpmnId();
    final var jobTwo = newRandomValidBpmnId();
    final var gateway =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(STAGE_ONE, stageWithJob("Stage one", "stageOne-task", jobOne))
            .serviceTask("review", t -> t.zeebeJobType(reviewJob))
            .exclusiveGateway("gateway");
    gateway.sequenceFlowId("again").conditionExpression("= again").connectTo(STAGE_ONE);
    gateway
        .defaultFlow()
        .subProcess(STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", jobTwo))
        .endEvent();
    deployProcessAndWaitForIt(client, gateway.done(), processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case loop");
    awaitCase(
        client,
        processInstanceKey,
        c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));

    // when
    completeJob(client, jobOne);

    // then
    final var afterFirstRun =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
              assertThat(stage(c, STAGE_ONE).getNextStageIds())
                  .containsExactlyInAnyOrder(STAGE_ONE, STAGE_TWO);
            });
    assertGetMatchesSearch(client, afterFirstRun);

    // when
    completeJob(client, reviewJob, Map.of("again", true));

    // then
    final var reentered =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, reentered);

    // when
    completeJob(client, jobOne);

    // then
    final var afterSecondRun =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
            });
    assertGetMatchesSearch(client, afterSecondRun);

    // when
    completeJob(client, reviewJob, Map.of("again", false));

    // then
    final var searched =
        awaitCase(
            client,
            processInstanceKey,
            c -> {
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
            });
    assertGetMatchesSearch(client, searched);
  }

  @Test
  void shouldActivateTheNextStageOnlyAfterTheTaskBetweenTheStagesCompletes() {
    // given
    final var deployed = startAndAwaitFirstStage();

    // when
    completeJob(client, deployed.jobOne());

    // then
    final var afterFirstStage =
        awaitCase(
            client,
            deployed.processInstanceKey(),
            c -> {
              assertThat(c.getState()).isEqualTo(CaseState.ACTIVE);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.NOT_STARTED);
              assertThat(stage(c, STAGE_ONE).isStart()).isTrue();
              assertThat(stage(c, STAGE_ONE).getNextStageIds()).containsExactly(STAGE_TWO);
            });
    assertGetMatchesSearch(client, afterFirstStage);

    // when
    completeJob(client, deployed.reviewJob());

    // then
    final var afterReview =
        awaitCase(
            client,
            deployed.processInstanceKey(),
            c -> {
              assertThat(stage(c, STAGE_TWO).getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.COMPLETED);
            });
    assertGetMatchesSearch(client, afterReview);
  }

  /**
   * Deploys and starts a fresh case, then waits for stageOne to be active, which also guarantees
   * the signal subscription of the alternative stage is open.
   */
  private static Deployed startAndAwaitFirstStage() {
    final var processId = newRandomValidBpmnId();
    final var jobOne = newRandomValidBpmnId();
    final var reviewJob = newRandomValidBpmnId();
    final var jobTwo = newRandomValidBpmnId();
    final var withdrawnJob = newRandomValidBpmnId();
    final var signal = newRandomValidBpmnId();

    final var builder = Bpmn.createExecutableProcess(processId).zeebeCase("=caseTitle");
    builder.eventSubProcess(
        WITHDRAWN,
        e ->
            e.name("Withdrawn")
                .zeebeStage(true)
                .startEvent()
                .interrupting(true)
                .signal(signal)
                .serviceTask("withdrawn-task", t -> t.zeebeJobType(withdrawnJob))
                .endEvent());
    final var model =
        builder
            .startEvent()
            .subProcess(STAGE_ONE, stageWithJob("Stage one", "stageOne-task", jobOne))
            .serviceTask("review", t -> t.zeebeJobType(reviewJob))
            .subProcess(STAGE_TWO, stageWithJob("Stage two", "stageTwo-task", jobTwo))
            .endEvent()
            .done();
    deployProcessAndWaitForIt(client, model, processId + ".bpmn");
    final var processInstanceKey = startCase(client, processId, "Case lifecycle");
    awaitCase(
        client,
        processInstanceKey,
        c -> assertThat(stage(c, STAGE_ONE).getState()).isEqualTo(CaseStageState.ACTIVE));
    return new Deployed(jobOne, reviewJob, jobTwo, withdrawnJob, signal, processInstanceKey);
  }

  /** Jobs and signal of one deployed case, unique per test. */
  private record Deployed(
      String jobOne,
      String reviewJob,
      String jobTwo,
      String withdrawnJob,
      String signal,
      long processInstanceKey) {}
}
