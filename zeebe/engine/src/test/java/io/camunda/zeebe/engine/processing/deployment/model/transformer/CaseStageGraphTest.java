/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.transformer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.el.ExpressionLanguage;
import io.camunda.zeebe.el.ExpressionLanguageFactory;
import io.camunda.zeebe.engine.processing.bpmn.clock.ZeebeFeelEngineClock;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableCase.ExecutableStage;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.BpmnTransformer;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
import io.camunda.zeebe.model.bpmn.builder.SubProcessBuilder;
import java.time.InstantSource;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Covers the stage graph of a case ({@link ExecutableStage#start()} and {@link
 * ExecutableStage#nextStageIds()}) that the process transformer computes at deployment.
 */
class CaseStageGraphTest {

  private static final String PROCESS_ID = "process";
  private static final String TITLE_VARIABLE = "loanTitle";

  private final ExpressionLanguage expressionLanguage =
      ExpressionLanguageFactory.createExpressionLanguage(
          new ZeebeFeelEngineClock(InstantSource.system()));
  private final BpmnTransformer transformer = new BpmnTransformer(expressionLanguage);

  @Test
  void shouldComputeStageGraphOfLoanCase() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    // the elements are created in document order: the stages are listed in that order
    final var underwriter =
        processBuilder
            .startEvent()
            .subProcess(
                "application-received",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "documents-checked",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "credit-assessment",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .exclusiveGateway("assessment-outcome")
            .subProcess(
                "underwriter-review",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var manual =
        underwriter
            .moveToNode("assessment-outcome")
            .subProcess(
                "manual-verification",
                stage -> stage.zeebeStage(true).embeddedSubProcess().startEvent().endEvent());
    final var join = manual.exclusiveGateway("join");
    underwriter.connectTo("join");
    final var decision =
        join.subProcess(
            "decision", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    // the loop back to an earlier stage is the last flow of the gateway
    underwriter.moveToNode("assessment-outcome").connectTo("documents-checked");
    final var end = decision.endEvent();
    processBuilder.eventSubProcess(
        "application-withdrawn",
        stage -> stage.zeebeStage(true).startEvent().signal("withdrawn").endEvent());
    final BpmnModelInstance model = end.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(
            ExecutableStage::elementId,
            ExecutableStage::alternative,
            ExecutableStage::start,
            ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("application-received", false, true, List.of("documents-checked")),
            tuple("documents-checked", false, false, List.of("credit-assessment")),
            tuple(
                "credit-assessment",
                false,
                false,
                List.of("underwriter-review", "manual-verification", "documents-checked")),
            tuple("underwriter-review", false, false, List.of("decision")),
            tuple("manual-verification", true, false, List.of("decision")),
            tuple("decision", false, false, List.of()),
            tuple("application-withdrawn", true, false, List.of()));
  }

  @Test
  void shouldFollowBoundaryEventOfStage() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    flow.moveToActivity("a")
        .boundaryEvent("timer")
        .timerWithDuration("PT1S")
        .subProcess("c", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final BpmnModelInstance model = flow.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("a", List.of("b", "c")), tuple("b", List.of()), tuple("c", List.of()));
  }

  @Test
  void shouldFollowLinkThrowToLinkCatch() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    processBuilder
        .startEvent()
        .subProcess("a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
        .intermediateThrowEvent("throw")
        .link("toB");
    final BpmnModelInstance model =
        processBuilder
            .startEvent("catch-start")
            .intermediateCatchEvent("catch")
            .link("toB")
            .subProcess(
                "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldKeepLoopBackToEarlierStage() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var gateway =
        processBuilder
            .startEvent()
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .exclusiveGateway("g");
    gateway.connectTo("a");
    final BpmnModelInstance model = gateway.endEvent().done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(
            ExecutableStage::elementId, ExecutableStage::start, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", true, List.of("b")), tuple("b", false, List.of("a")));
  }

  @Test
  void shouldComputeSeveralStartStages() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    processBuilder
        .startEvent()
        .subProcess("a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final BpmnModelInstance model =
        processBuilder
            .startEvent("msg-start")
            .message("m")
            .subProcess(
                "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::start)
        .containsExactly(tuple("a", true), tuple("b", true));
  }

  @Test
  void shouldComputeParallelStages() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var fork =
        processBuilder
            .startEvent()
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .parallelGateway("fork");
    final var b =
        fork.subProcess(
            "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var c =
        fork.subProcess(
            "c", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var join = b.parallelGateway("join");
    c.connectTo("join");
    final BpmnModelInstance model =
        join.subProcess(
                "d", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("a", List.of("b", "c")),
            tuple("b", List.of("d")),
            tuple("c", List.of("d")),
            tuple("d", List.of()));
  }

  @Test
  void shouldComputeAlternativePathThatMergesBack() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var gateway =
        processBuilder
            .startEvent()
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .exclusiveGateway("g");
    gateway.subProcess(
        "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var alternative =
        gateway.subProcess(
            "x", stage -> stage.zeebeStage(true).embeddedSubProcess().startEvent().endEvent());
    final BpmnModelInstance model = alternative.connectTo("b").done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("a", List.of("b", "x")), tuple("b", List.of()), tuple("x", List.of("b")));
  }

  @Test
  void shouldWalkThroughNonStageElements() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final BpmnModelInstance model =
        processBuilder
            .startEvent()
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .task("t")
            .exclusiveGateway("g")
            .intermediateCatchEvent("timer")
            .timerWithDuration("PT1S")
            .subProcess(
                "plain", subProcess -> subProcess.embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(
            ExecutableStage::elementId, ExecutableStage::start, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", true, List.of("b")), tuple("b", false, List.of()));
  }

  @Test
  @Timeout(5)
  void shouldTerminateOnCycleWithoutStage() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var gateway =
        processBuilder
            .startEvent()
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .task("t1")
            .exclusiveGateway("g");
    gateway.connectTo("t1");
    final BpmnModelInstance model =
        gateway
            .subProcess(
                "b", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldGiveEventSubProcessStageNoEdges() {
    // when
    final ExecutableProcess process = transform(modelWithEventSubProcess());

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(
            ExecutableStage::elementId, ExecutableStage::start, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", true, List.of()), tuple("e", false, List.of()));
  }

  private BpmnModelInstance modelWithEventSubProcess() {
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var start = processBuilder.startEvent("s");
    final var end =
        start
            .subProcess(
                "a", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .endEvent();
    processBuilder.eventSubProcess(
        "e", stage -> stage.zeebeStage(true).startEvent().signal("stage-signal").endEvent());
    // flows touching the event sub-process are invalid BPMN; they make the guards observable:
    // without them the graph walk reaches "e" from the start event and from "e" onwards to "a"
    start.connectTo("e").connectTo("a");
    return end.done();
  }

  @Test
  void shouldFollowBoundaryEventOfNonStageElement() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var task =
        processBuilder.startEvent().subProcess("a", CaseStageGraphTest::stage).task("t");
    task.boundaryEvent("timer")
        .timerWithDuration("PT1S")
        .subProcess("b", CaseStageGraphTest::stage);
    final BpmnModelInstance model = task.endEvent().done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(
            ExecutableStage::elementId, ExecutableStage::start, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", true, List.of("b")), tuple("b", false, List.of()));
  }

  @Test
  void shouldFollowBoundaryEventThroughNonStageElements() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .subProcess("b", CaseStageGraphTest::stage);
    flow.moveToActivity("a")
        .boundaryEvent("timer")
        .timerWithDuration("PT1S")
        .task("t")
        .exclusiveGateway("g")
        .subProcess("c", CaseStageGraphTest::stage);
    final BpmnModelInstance model = flow.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("a", List.of("b", "c")), tuple("b", List.of()), tuple("c", List.of()));
  }

  @Test
  void shouldFollowFlowAndBoundaryEventOfRegularElement() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .userTask("t")
            .subProcess("b", CaseStageGraphTest::stage);
    flow.moveToActivity("t")
        .boundaryEvent("timer")
        .timerWithDuration("PT1S")
        .subProcess("c", CaseStageGraphTest::stage);
    final BpmnModelInstance model = flow.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("a", List.of("b", "c")), tuple("b", List.of()), tuple("c", List.of()));
  }

  @Test
  void shouldFollowSeveralBoundaryEventsOfStage() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .subProcess("d", CaseStageGraphTest::stage);
    flow.moveToActivity("a")
        .boundaryEvent("timer1")
        .timerWithDuration("PT1S")
        .subProcess("b", CaseStageGraphTest::stage);
    flow.moveToActivity("a")
        .boundaryEvent("timer2")
        .timerWithDuration("PT2S")
        .subProcess("c", CaseStageGraphTest::stage);
    final BpmnModelInstance model = flow.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(
            tuple("a", List.of("d", "b", "c")),
            tuple("d", List.of()),
            tuple("b", List.of()),
            tuple("c", List.of()));
  }

  @Test
  void shouldIgnoreBoundaryEventWithoutOutgoingFlow() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .subProcess("b", CaseStageGraphTest::stage);
    flow.moveToActivity("a").boundaryEvent("timer").timerWithDuration("PT1S");
    final BpmnModelInstance model = flow.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldNotFollowCompensationHandler() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var flow =
        processBuilder
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .subProcess("b", CaseStageGraphTest::stage);
    flow.moveToActivity("a")
        .boundaryEvent("compensation")
        .compensation(handler -> handler.subProcess("undo", CaseStageGraphTest::stage));
    final BpmnModelInstance model = flow.done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()), tuple("undo", List.of()));
  }

  @Test
  void shouldComputeStartStageReachedThroughLink() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    processBuilder.startEvent().intermediateThrowEvent("throw").link("toA");
    final BpmnModelInstance model =
        processBuilder
            .startEvent("catch-start")
            .intermediateCatchEvent("catch")
            .link("toA")
            .subProcess("a", CaseStageGraphTest::stage)
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::start)
        .containsExactly(tuple("a", true));
  }

  @Test
  @Timeout(5)
  void shouldTerminateOnLoopOfLinkEvents() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    processBuilder
        .startEvent()
        .subProcess("a", CaseStageGraphTest::stage)
        .intermediateThrowEvent("throw-first")
        .link("first");
    processBuilder
        .startEvent("first-start")
        .intermediateCatchEvent("catch-first")
        .link("first")
        .intermediateThrowEvent("throw-second")
        .link("second");
    final var gateway =
        processBuilder
            .startEvent("second-start")
            .intermediateCatchEvent("catch-second")
            .link("second")
            .exclusiveGateway("g");
    gateway.intermediateThrowEvent("throw-back").link("first");
    final BpmnModelInstance model = gateway.subProcess("b", CaseStageGraphTest::stage).done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldWalkThroughCallActivityBetweenStages() {
    // given
    final BpmnModelInstance model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .callActivity("call", call -> call.zeebeProcessId("child"))
            .subProcess("b", CaseStageGraphTest::stage)
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldWalkThroughThrowEventsBetweenStages() {
    // given
    final BpmnModelInstance model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .intermediateThrowEvent("none-throw")
            .intermediateThrowEvent("signal-throw")
            .signal("stage-signal")
            .subProcess("b", CaseStageGraphTest::stage)
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldComputeStartStageAfterNonStageElement() {
    // given
    final BpmnModelInstance model =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .userTask("t")
            .subProcess("a", CaseStageGraphTest::stage)
            .done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::start)
        .containsExactly(tuple("a", true));
  }

  @Test
  void shouldListNextStageOnceWhenReachedByDuplicateFlows() {
    // given
    final ProcessBuilder processBuilder =
        Bpmn.createExecutableProcess(PROCESS_ID).zeebeCase(TITLE_VARIABLE);
    final var fork =
        processBuilder
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .parallelGateway("fork");
    fork.subProcess("b", CaseStageGraphTest::stage);
    // Going through t also checks the walker can step over non-stage things.
    final BpmnModelInstance model = fork.task("t").connectTo("b").done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("b")), tuple("b", List.of()));
  }

  @Test
  void shouldKeepSelfLoopOfStage() {
    // given
    final var gateway =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .subProcess("a", CaseStageGraphTest::stage)
            .exclusiveGateway("g");
    gateway.connectTo("a");
    final BpmnModelInstance model = gateway.endEvent().done();

    // when
    final ExecutableProcess process = transform(model);

    // then
    assertThat(process.getCaseDefinition().stages())
        .extracting(ExecutableStage::elementId, ExecutableStage::nextStageIds)
        .containsExactly(tuple("a", List.of("a")));
  }

  private static void stage(final SubProcessBuilder stage) {
    stage.zeebeStage().embeddedSubProcess().startEvent().endEvent();
  }

  private ExecutableProcess transform(final BpmnModelInstance model) {
    return transformer.transformDefinitions(model).getFirst();
  }
}
