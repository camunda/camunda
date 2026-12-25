/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.model.bpmn.validation;

import static io.camunda.zeebe.model.bpmn.validation.ExpectedValidationResult.expect;

import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.EventSubProcessBuilder;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
import io.camunda.zeebe.model.bpmn.builder.SubProcessBuilder;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCase;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeStage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class ZeebeCasePathValidationTest {

  private static final String CASE_TITLE = "caseTitle";
  private static final String NO_PATH_MESSAGE =
      "The case in process '%s' must have at least one path from a start event to an end that passes only through stages that are not alternative, but every path passes through a stage with 'alternative' set to 'true'";

  @Test
  void shouldAcceptPathThroughNonAlternativeStage() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("regular-stage")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .subProcess("stage", stage(false))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldAcceptPathThroughStageWithoutAlternativeAttribute() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("stage-without-alternative")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .subProcess("stage", stage -> stage.zeebeStage().embeddedSubProcess().startEvent())
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldAcceptSequenceOfRegularStagesAndOtherElements() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("sequence")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .manualTask("task")
            .subProcess("stage-a", stage(false))
            .subProcess(
                "plain-sub-process", subProcess -> subProcess.embeddedSubProcess().startEvent())
            .subProcess("stage-b", stage(false))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldAcceptForkWithOneNonAlternativeBranch() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("fork-with-one-regular-branch")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .parallelGateway("fork")
            .subProcess("alternative-stage", stage(true))
            .endEvent("end-alternative")
            .moveToNode("fork")
            .subProcess("regular-stage", stage(false))
            .endEvent("end-regular")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldAcceptAlternativeStageThatCanBeBypassed() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("bypass")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .parallelGateway("fork")
            .subProcess("alternative-stage", stage(true))
            .parallelGateway("join")
            .endEvent()
            .moveToNode("fork")
            .connectTo("join")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldAcceptCaseWithoutStage() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("no-stage")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .manualTask("task")
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldNotApplyPathRuleWithoutCaseMarker() {
    // given: the stage is rejected by its own validator, the path rule only applies to cases
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("no-case")
            .startEvent()
            .subProcess("stage", stage(true))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process,
        expect(
            ZeebeStage.class,
            "The stage marker 'zeebe:stage' is only allowed in a process that is marked as a case with 'zeebe:case'"));
  }

  @Test
  void shouldRejectSingleAlternativeStageOnTheOnlyPath() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("single-alternative")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .subProcess("stage", stage(true))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process, expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "single-alternative")));
  }

  @Test
  void shouldRejectAlternativeStageBehindOtherElements() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("alternative-behind-task")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .manualTask("task")
            .subProcess("regular-stage", stage(false))
            .subProcess("alternative-stage", stage(true))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process,
        expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "alternative-behind-task")));
  }

  @Test
  void shouldRejectForkWhereAllBranchesAreAlternative() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("fork-all-alternative")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .parallelGateway("fork")
            .subProcess("alternative-a", stage(true))
            .endEvent("end-a")
            .moveToNode("fork")
            .subProcess("alternative-b", stage(true))
            .endEvent("end-b")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process, expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "fork-all-alternative")));
  }

  @Test
  void shouldAcceptLoopThroughAlternativeStageWithExitBeforeIt() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("loop-with-exit")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .exclusiveGateway("join")
            .exclusiveGateway("decide")
            .conditionExpression("=again")
            .subProcess("alternative-stage", stage(true))
            .connectTo("join")
            .moveToNode("decide")
            .conditionExpression("=not(again)")
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldAcceptLoopBackToRegularStage() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("loop-regular-stage")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .exclusiveGateway("join")
            .subProcess("regular-stage", stage(false))
            .exclusiveGateway("decide")
            .sequenceFlowId("again")
            .conditionExpression("=again")
            .connectTo("join")
            .moveToNode("decide")
            .conditionExpression("=not(again)")
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldRejectLoopWithoutExitOnNonAlternativePath() {
    // given: the loop never reaches an end, and the only exit passes the alternative stage
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("loop-without-exit")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .exclusiveGateway("join")
            .subProcess("regular-stage", stage(false))
            .exclusiveGateway("decide")
            .sequenceFlowId("again")
            .conditionExpression("=again")
            .connectTo("join")
            .moveToNode("decide")
            .conditionExpression("=not(again)")
            .subProcess("alternative-stage", stage(true))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process, expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "loop-without-exit")));
  }

  @Test
  void shouldAcceptPathThroughBoundaryEventDetour() {
    // given: the regular flow is blocked by the alternative stage, the detour is not
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("boundary-detour")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .manualTask("task")
            .boundaryEvent("boundary")
            .signal("signal")
            .endEvent("end-detour")
            .moveToActivity("task")
            .subProcess("alternative-stage", stage(true))
            .endEvent("end")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldRejectBoundaryEventOnAlternativeStage() {
    // given: the boundary event can only fire while the alternative stage is active
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("boundary-on-alternative")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .subProcess("alternative-stage", stage(true))
            .boundaryEvent("boundary")
            .signal("signal")
            .endEvent("end-detour")
            .moveToActivity("alternative-stage")
            .endEvent("end")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process,
        expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "boundary-on-alternative")));
  }

  @Test
  void shouldRejectBoundaryEventDetourThatLeadsToAlternativeStage() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("boundary-to-alternative")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .manualTask("task")
            .boundaryEvent("boundary")
            .signal("signal")
            .subProcess("alternative-a", stage(true))
            .endEvent("end-detour")
            .moveToActivity("task")
            .subProcess("alternative-b", stage(true))
            .endEvent("end")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process,
        expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "boundary-to-alternative")));
  }

  @Test
  void shouldRejectBoundaryEventWithoutOutgoingFlowAsEnd() {
    // given: a boundary event without a sequence flow is not an end of the case
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("boundary-without-flow")
            .zeebeCase(CASE_TITLE)
            .startEvent()
            .manualTask("task")
            .boundaryEvent("boundary")
            .signal("signal")
            .moveToActivity("task")
            .subProcess("alternative-stage", stage(true))
            .endEvent("end")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process, expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "boundary-without-flow")));
  }

  @Test
  void shouldRejectAlternativeStageBehindLinkEvent() {
    // given
    final ProcessBuilder process =
        Bpmn.createExecutableProcess("link-to-alternative").zeebeCase(CASE_TITLE);
    process.startEvent().intermediateThrowEvent("throw").link("link");
    final BpmnModelInstance model =
        process
            .linkCatchEvent("catch")
            .link("link")
            .subProcess("alternative-stage", stage(true))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        model, expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "link-to-alternative")));
  }

  @Test
  void shouldAcceptRegularStageBehindLinkEvent() {
    // given
    final ProcessBuilder process =
        Bpmn.createExecutableProcess("link-to-regular").zeebeCase(CASE_TITLE);
    process.startEvent().intermediateThrowEvent("throw").link("link");
    final BpmnModelInstance model =
        process
            .linkCatchEvent("catch")
            .link("link")
            .subProcess("regular-stage", stage(false))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(model);
  }

  @Test
  void shouldNotCountEventSubProcessStageAsPath() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("event-stage-and-alternative")
            .zeebeCase(CASE_TITLE)
            .eventSubProcess(
                "event-stage", stage -> stage.zeebeStage(true).startEvent().signal("s").endEvent())
            .startEvent()
            .subProcess("alternative-stage", stage(true))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process,
        expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "event-stage-and-alternative")));
  }

  @Test
  void shouldAcceptEventSubProcessStageNextToRegularStage() {
    // given
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("event-stage-and-regular")
            .zeebeCase(CASE_TITLE)
            .eventSubProcess(
                "event-stage", stage -> stage.zeebeStage(true).startEvent().signal("s").endEvent())
            .startEvent()
            .subProcess("regular-stage", stage(false))
            .endEvent()
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @ParameterizedTest(name = "with event sub-process stage: {0}")
  @ValueSource(booleans = {false, true})
  void shouldAcceptLoopWithoutEndWithOrWithoutEventSubProcessStage(
      final boolean withEventSubProcessStage) {
    // given: start -> task -> gateway -> back to the task, no end
    final ProcessBuilder builder =
        Bpmn.createExecutableProcess("loop-without-end").zeebeCase(CASE_TITLE);
    if (withEventSubProcessStage) {
      builder.eventSubProcess("event-stage", ZeebeCasePathValidationTest::timerEventStage);
    }
    final BpmnModelInstance process =
        builder
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType("work"))
            .exclusiveGateway("decide")
            .connectTo("task")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @ParameterizedTest(name = "with event sub-process stage: {0}")
  @ValueSource(booleans = {false, true})
  void shouldAcceptRegularStageAndLoopWithoutEndWithOrWithoutEventSubProcessStage(
      final boolean withEventSubProcessStage) {
    // given: start -> regular stage -> task -> gateway -> back to the task, no end
    final ProcessBuilder builder =
        Bpmn.createExecutableProcess("regular-stage-and-loop-without-end").zeebeCase(CASE_TITLE);
    if (withEventSubProcessStage) {
      builder.eventSubProcess("event-stage", ZeebeCasePathValidationTest::timerEventStage);
    }
    final BpmnModelInstance process =
        builder
            .startEvent()
            .subProcess("regular-stage", stage(false))
            .serviceTask("task", task -> task.zeebeJobType("work"))
            .exclusiveGateway("decide")
            .connectTo("task")
            .done();

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  @Test
  void shouldRejectAlternativeStageInModelWithoutOutgoingElements() {
    // given: the flow nodes have no optional outgoing children, only the sequence flows connect
    final BpmnModelInstance process =
        modelWithoutOutgoingElements(
            "no-outgoing-alternative",
            String.join(
                "\n",
                "<bpmn:startEvent id=\"start\" />",
                "<bpmn:subProcess id=\"stage\">",
                "  <bpmn:extensionElements><zeebe:stage alternative=\"true\" /></bpmn:extensionElements>",
                "  <bpmn:startEvent id=\"stage-start\" />",
                "</bpmn:subProcess>",
                "<bpmn:endEvent id=\"end\" />",
                "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"start\" targetRef=\"stage\" />",
                "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"stage\" targetRef=\"end\" />"));

    // when/then
    ProcessValidationUtil.assertThatProcessHasViolations(
        process,
        expect(ZeebeCase.class, String.format(NO_PATH_MESSAGE, "no-outgoing-alternative")));
  }

  @Test
  void shouldAcceptBoundaryEventDetourInModelWithoutOutgoingElements() {
    // given: the flow nodes have no optional outgoing children, only the sequence flows connect
    final BpmnModelInstance process =
        modelWithoutOutgoingElements(
            "no-outgoing-detour",
            String.join(
                "\n",
                "<bpmn:startEvent id=\"start\" />",
                "<bpmn:manualTask id=\"task\" />",
                "<bpmn:boundaryEvent id=\"boundary\" attachedToRef=\"task\">",
                "  <bpmn:signalEventDefinition signalRef=\"signal\" />",
                "</bpmn:boundaryEvent>",
                "<bpmn:subProcess id=\"stage\">",
                "  <bpmn:extensionElements><zeebe:stage alternative=\"true\" /></bpmn:extensionElements>",
                "  <bpmn:startEvent id=\"stage-start\" />",
                "</bpmn:subProcess>",
                "<bpmn:endEvent id=\"end\" />",
                "<bpmn:endEvent id=\"end-detour\" />",
                "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"start\" targetRef=\"task\" />",
                "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"task\" targetRef=\"stage\" />",
                "<bpmn:sequenceFlow id=\"f3\" sourceRef=\"stage\" targetRef=\"end\" />",
                "<bpmn:sequenceFlow id=\"f4\" sourceRef=\"boundary\" targetRef=\"end-detour\" />"));

    // when/then
    ProcessValidationUtil.assertThatProcessIsValid(process);
  }

  private static BpmnModelInstance modelWithoutOutgoingElements(
      final String processId, final String processElementsXml) {
    final String xml =
        String.join(
            "\n",
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
            "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\"",
            "                  xmlns:zeebe=\"http://camunda.org/schema/zeebe/1.0\"",
            "                  targetNamespace=\"http://bpmn.io/schema/bpmn\">",
            "  <bpmn:signal id=\"signal\" name=\"signal\" />",
            "  <bpmn:process id=\"" + processId + "\" isExecutable=\"true\">",
            "    <bpmn:extensionElements><zeebe:case title=\"caseTitle\" /></bpmn:extensionElements>",
            processElementsXml,
            "  </bpmn:process>",
            "</bpmn:definitions>");
    return Bpmn.readModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private static void timerEventStage(final EventSubProcessBuilder eventSubProcess) {
    eventSubProcess
        .zeebeStage(true)
        .startEvent()
        .interrupting(true)
        .timerWithDuration("PT1H")
        .endEvent();
  }

  private static Consumer<SubProcessBuilder> stage(final boolean alternative) {
    return stage -> stage.zeebeStage(alternative).embeddedSubProcess().startEvent();
  }
}
