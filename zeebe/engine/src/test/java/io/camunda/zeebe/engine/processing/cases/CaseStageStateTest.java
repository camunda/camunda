/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.AdHocSubProcessBuilder;
import io.camunda.zeebe.model.bpmn.builder.SubProcessBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.function.Consumer;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/** Verifies that the state of a stage follows the lifecycle of its sub-process element instance. */
public final class CaseStageStateTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String TITLE_VARIABLE = "loanTitle";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  // ---------------------------------------------------------------------------------------------
  // Embedded sub-process stages
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldActivateStage() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess("stage", stage("task", processId))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = createInstance(processId);

    // then
    final var caseCreated = awaitCaseCreated(processInstanceKey);
    final var activated = awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);
    assertThat(activated.getKey()).isEqualTo(caseCreated.getValue().getCaseKey());
    assertThat(activated.getValue().getCaseKey()).isEqualTo(caseCreated.getValue().getCaseKey());
    assertThat(activated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);
    assertThat(activated.getValue().getName()).isEqualTo("stage");
    assertThat(activated.getValue().getProcessInstanceKey()).isEqualTo(processInstanceKey);
    assertWrittenInSameStepAfter(
        activated,
        awaitElement(processInstanceKey, "stage", ProcessInstanceIntent.ELEMENT_ACTIVATED));
  }

  @Test
  public void shouldCompleteStage() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess("stage", stage("task", processId))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    final var completed = awaitStage(processInstanceKey, "stage", CaseStageIntent.COMPLETED);
    assertThat(completed.getValue().getState()).isEqualTo(CaseStageState.COMPLETED);
  }

  @Test
  public void shouldCompleteStageWhenTerminateEndEventEndsIt() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess(
                    "stage",
                    stage -> {
                      final var fork =
                          stage
                              .zeebeStage()
                              .embeddedSubProcess()
                              .startEvent()
                              .parallelGateway("fork");
                      fork.serviceTask("task", task -> task.zeebeJobType(processId))
                          .endEvent("terminate", end -> end.terminate());
                      fork.moveToNode("fork")
                          .serviceTask("other", task -> task.zeebeJobType(processId + "-other"))
                          .endEvent();
                    })
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    final var completed = awaitStage(processInstanceKey, "stage", CaseStageIntent.COMPLETED);
    assertThat(completed.getValue().getState()).isEqualTo(CaseStageState.COMPLETED);
    assertThat(stageRecords(processInstanceKey))
        .containsExactly(
            tuple("stage", CaseStageIntent.CREATED),
            tuple("stage", CaseStageIntent.ACTIVATED),
            tuple("stage", CaseStageIntent.COMPLETED));
  }

  @Test
  public void shouldTerminateStageWhenBoundaryEventInterruptsIt() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var stage =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .subProcess("stage", stage("task", processId));
    stage
        .boundaryEvent("done", boundary -> boundary.cancelActivity(true).signal(signalName))
        .endEvent();
    ENGINE.deployment().withXmlResource(stage.endEvent().done()).deploy();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.signal().withSignalName(signalName).broadcast();

    // then
    final var terminated = awaitStage(processInstanceKey, "stage", CaseStageIntent.TERMINATED);
    assertThat(terminated.getValue().getState()).isEqualTo(CaseStageState.TERMINATED);
    assertWrittenInSameStepAfter(
        terminated,
        awaitElement(processInstanceKey, "stage", ProcessInstanceIntent.ELEMENT_TERMINATED));
    assertThat(terminated.getPosition())
        .isLessThan(
            awaitElement(processInstanceKey, "done", ProcessInstanceIntent.ELEMENT_ACTIVATING)
                .getPosition());
  }

  @Test
  public void shouldTerminateStageBeforeCaseWhenCaseIsCanceled() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess("stage", stage("task", processId))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    final var terminated = awaitStage(processInstanceKey, "stage", CaseStageIntent.TERMINATED);
    assertBeforeCaseTerminated(terminated, processInstanceKey);
  }

  @Test
  public void shouldActivateStageAgainWhenLoopEntersIt() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var gateway =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .subProcess("first", stage("first-task", processId + "-first"))
            .exclusiveGateway("gateway");
    gateway.sequenceFlowId("again").conditionExpression("= again").connectTo("first");
    gateway
        .defaultFlow()
        .subProcess("second", stage("second-task", processId + "-second"))
        .endEvent();
    ENGINE.deployment().withXmlResource(gateway.done()).deploy();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "my case")
            .withVariable("again", true)
            .create();

    // when
    completeJob(processInstanceKey, processId + "-first", 0, true);
    completeJob(processInstanceKey, processId + "-first", 1, false);
    completeJob(processInstanceKey, processId + "-second", 0, false);

    // then
    assertThat(stageRecords(processInstanceKey))
        .containsExactly(
            tuple("first", CaseStageIntent.CREATED),
            tuple("second", CaseStageIntent.CREATED),
            tuple("first", CaseStageIntent.ACTIVATED),
            tuple("first", CaseStageIntent.COMPLETED),
            tuple("first", CaseStageIntent.ACTIVATED),
            tuple("first", CaseStageIntent.COMPLETED),
            tuple("second", CaseStageIntent.ACTIVATED),
            tuple("second", CaseStageIntent.COMPLETED));
  }

  @Test
  public void shouldNotChangeStageStateForNestedSubProcess() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess(
                    "stage",
                    stage ->
                        stage
                            .zeebeStage()
                            .embeddedSubProcess()
                            .startEvent()
                            .subProcess(
                                "nested",
                                nested ->
                                    nested
                                        .embeddedSubProcess()
                                        .startEvent()
                                        .serviceTask("task", task -> task.zeebeJobType(processId))
                                        .endEvent())
                            .endEvent())
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = createInstance(processId);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    assertThat(stageRecords(processInstanceKey))
        .containsExactly(
            tuple("stage", CaseStageIntent.CREATED),
            tuple("stage", CaseStageIntent.ACTIVATED),
            tuple("stage", CaseStageIntent.COMPLETED));
  }

  @Test
  public void shouldNotWriteStageEventsForSubProcessWithoutStageMarker() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess("stage", stage("stage-task", processId))
                .subProcess(
                    "plain",
                    plain ->
                        plain
                            .embeddedSubProcess()
                            .startEvent()
                            .serviceTask(
                                "plain-task", task -> task.zeebeJobType(processId + "-plain"))
                            .endEvent())
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = createInstance(processId);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();
    ENGINE.job().ofInstance(processInstanceKey).withType(processId + "-plain").complete();

    // then
    assertThat(stageRecords(processInstanceKey))
        .extracting(tuple -> tuple.toList().get(0))
        .containsOnly("stage");
  }

  // ---------------------------------------------------------------------------------------------
  // Ad-hoc sub-process stages
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldActivateAndCompleteAdHocStage() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .adHocSubProcess("stage", adHocStage(processId))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = createAdHocInstance(processId);

    // then
    final var activated = awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);
    assertThat(activated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    final var completed = awaitStage(processInstanceKey, "stage", CaseStageIntent.COMPLETED);
    assertThat(completed.getValue().getState()).isEqualTo(CaseStageState.COMPLETED);
  }

  @Test
  public void shouldActivateJobWorkerAdHocStage() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .adHocSubProcess(
                    "stage",
                    adHoc -> {
                      adHoc.zeebeStage();
                      adHoc.task("A");
                    })
                .zeebeJobType(processId)
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = createInstance(processId);

    // then
    final var activated = awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);
    assertThat(activated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);
  }

  @Test
  public void shouldTerminateAdHocStageWhenBoundaryEventInterruptsIt() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var stage =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase(TITLE_VARIABLE)
            .startEvent()
            .adHocSubProcess("stage", adHocStage(processId));
    stage
        .boundaryEvent("done", boundary -> boundary.cancelActivity(true).signal(signalName))
        .endEvent();
    ENGINE.deployment().withXmlResource(stage.endEvent().done()).deploy();
    final long processInstanceKey = createAdHocInstance(processId);
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.signal().withSignalName(signalName).broadcast();

    // then
    final var terminated = awaitStage(processInstanceKey, "stage", CaseStageIntent.TERMINATED);
    assertThat(terminated.getValue().getState()).isEqualTo(CaseStageState.TERMINATED);
    assertWrittenInSameStepAfter(
        terminated,
        awaitElement(processInstanceKey, "stage", ProcessInstanceIntent.ELEMENT_TERMINATED));
    assertThat(terminated.getPosition())
        .isLessThan(
            awaitElement(processInstanceKey, "done", ProcessInstanceIntent.ELEMENT_ACTIVATING)
                .getPosition());
  }

  @Test
  public void shouldTerminateAdHocStageBeforeCaseWhenCaseIsCanceled() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .adHocSubProcess("stage", adHocStage(processId))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = createAdHocInstance(processId);
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    final var terminated = awaitStage(processInstanceKey, "stage", CaseStageIntent.TERMINATED);
    assertBeforeCaseTerminated(terminated, processInstanceKey);
  }

  // ---------------------------------------------------------------------------------------------
  // Event sub-process stages
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldTerminateStageWhenAlternativeStageInterruptsCase() {
    // given
    final var processId = deployWithAlternativeStage();
    final long processInstanceKey = createInstance(processId.processId());
    awaitStage(processInstanceKey, "stage", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.signal().withSignalName(processId.signalName()).broadcast();

    // then
    final var stageTerminated = awaitStage(processInstanceKey, "stage", CaseStageIntent.TERMINATED);
    final var alternativeActivated =
        awaitStage(processInstanceKey, "alternative", CaseStageIntent.ACTIVATED);
    assertThat(alternativeActivated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);
    assertWrittenInSameStepAfter(
        stageTerminated,
        awaitElement(processInstanceKey, "stage", ProcessInstanceIntent.ELEMENT_TERMINATED));
    assertWrittenInSameStepAfter(
        alternativeActivated,
        awaitElement(processInstanceKey, "alternative", ProcessInstanceIntent.ELEMENT_ACTIVATED));
    assertThat(stageTerminated.getPosition()).isLessThan(alternativeActivated.getPosition());
  }

  @Test
  public void shouldCompleteAlternativeStage() {
    // given
    final var deployed = deployWithAlternativeStage();
    final long processInstanceKey = createInstance(deployed.processId());
    ENGINE.signal().withSignalName(deployed.signalName()).broadcast();
    awaitStage(processInstanceKey, "alternative", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(deployed.reviewType()).complete();

    // then
    final var completed = awaitStage(processInstanceKey, "alternative", CaseStageIntent.COMPLETED);
    assertThat(completed.getValue().getState()).isEqualTo(CaseStageState.COMPLETED);
  }

  @Test
  public void shouldTerminateAlternativeStageBeforeCaseWhenCaseIsCanceled() {
    // given
    final var deployed = deployWithAlternativeStage();
    final long processInstanceKey = createInstance(deployed.processId());
    ENGINE.signal().withSignalName(deployed.signalName()).broadcast();
    awaitStage(processInstanceKey, "alternative", CaseStageIntent.ACTIVATED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    final var terminated =
        awaitStage(processInstanceKey, "alternative", CaseStageIntent.TERMINATED);
    assertBeforeCaseTerminated(terminated, processInstanceKey);
  }

  // ---------------------------------------------------------------------------------------------
  // Start instructions and modification
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldActivateStageWhenStartInstructionTargetsElementInsideIt() {
    // given
    final var processId = deployTwoStages();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "my case")
            .withStartInstruction("task1")
            .create();

    // then
    final var activated = awaitStage(processInstanceKey, "first", CaseStageIntent.ACTIVATED);
    assertThat(activated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);
  }

  @Test
  public void shouldActivateStageWhenStartInstructionTargetsIt() {
    // given
    final var processId = deployTwoStages();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "my case")
            .withStartInstruction("first")
            .create();

    // then
    final var activated = awaitStage(processInstanceKey, "first", CaseStageIntent.ACTIVATED);
    assertThat(activated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);
  }

  @Test
  public void shouldActivateStageWhenModificationActivatesElementInsideIt() {
    // given
    final var processId = deployTwoStages();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "first", CaseStageIntent.ACTIVATED);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("task2")
        .modify();

    // then
    final var activated = awaitStage(processInstanceKey, "second", CaseStageIntent.ACTIVATED);
    assertThat(activated.getValue().getState()).isEqualTo(CaseStageState.ACTIVE);
  }

  @Test
  public void shouldTerminateStageWhenModificationTerminatesIt() {
    // given
    final var processId = deployTwoStages();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "first", CaseStageIntent.ACTIVATED);
    final long firstKey =
        awaitElement(processInstanceKey, "first", ProcessInstanceIntent.ELEMENT_ACTIVATED).getKey();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("task2")
        .terminateElement(firstKey)
        .modify();

    // then
    final var terminated = awaitStage(processInstanceKey, "first", CaseStageIntent.TERMINATED);
    assertThat(terminated.getValue().getState()).isEqualTo(CaseStageState.TERMINATED);
  }

  @Test
  public void shouldTerminateStageWhenModificationTerminatesItsLastChild() {
    // given
    final var processId = deployTwoStages();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "first", CaseStageIntent.ACTIVATED);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("task2")
        .terminateElements("task1")
        .modify();

    // then
    final var terminated = awaitStage(processInstanceKey, "first", CaseStageIntent.TERMINATED);
    assertThat(terminated.getValue().getState()).isEqualTo(CaseStageState.TERMINATED);
  }

  @Test
  public void shouldTerminateStageBeforeCaseWhenModificationTerminatesCase() {
    // given
    final var processId = deployTwoStages();
    final long processInstanceKey = createInstance(processId);
    awaitStage(processInstanceKey, "first", CaseStageIntent.ACTIVATED);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElements("task1")
        .modify();

    // then
    final var terminated = awaitStage(processInstanceKey, "first", CaseStageIntent.TERMINATED);
    assertBeforeCaseTerminated(terminated, processInstanceKey);
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  /** An embedded stage with a single service task that waits for a job of the given type. */
  private static Consumer<SubProcessBuilder> stage(final String taskId, final String jobType) {
    return stage ->
        stage
            .zeebeStage()
            .embeddedSubProcess()
            .startEvent()
            .serviceTask(taskId, task -> task.zeebeJobType(jobType))
            .endEvent();
  }

  /**
   * Deploys a case with the embedded stage {@code stage} and the alternative event sub-process
   * stage {@code alternative}, which starts on the signal and waits for a {@code review} job.
   */
  private static DeployedAlternative deployWithAlternativeStage() {
    final var processId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var reviewType = processId + "-review";
    final var process = Bpmn.createExecutableProcess(processId).zeebeCase(TITLE_VARIABLE);
    process.eventSubProcess(
        "alternative",
        alternative ->
            alternative
                .zeebeStage(true)
                .startEvent()
                .interrupting(true)
                .signal(signalName)
                .serviceTask("review", task -> task.zeebeJobType(reviewType))
                .endEvent());
    ENGINE
        .deployment()
        .withXmlResource(
            process.startEvent().subProcess("stage", stage("task", processId)).endEvent().done())
        .deploy();
    return new DeployedAlternative(processId, signalName, reviewType);
  }

  /** An ad-hoc stage that activates its service task {@code task}, waiting for a job. */
  private static Consumer<AdHocSubProcessBuilder> adHocStage(final String jobType) {
    return adHoc -> {
      adHoc.zeebeStage();
      adHoc.zeebeActiveElementsCollectionExpression("activateElements");
      adHoc.serviceTask("task", task -> task.zeebeJobType(jobType));
    };
  }

  private static long createAdHocInstance(final String processId) {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable(TITLE_VARIABLE, "my case")
        .withVariable("activateElements", List.of("task"))
        .create();
  }

  /**
   * Deploys a case with the stages {@code first} (task {@code task1}) and {@code second} (task
   * {@code task2}), in sequence.
   */
  private static String deployTwoStages() {
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase(TITLE_VARIABLE)
                .startEvent()
                .subProcess("first", stage("task1", processId + "-1"))
                .subProcess("second", stage("task2", processId + "-2"))
                .endEvent()
                .done())
        .deploy();
    return processId;
  }

  private static long createInstance(final String processId) {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable(TITLE_VARIABLE, "my case")
        .create();
  }

  /** Completes the {@code index}-th job of the type, setting the variable {@code again}. */
  private static void completeJob(
      final long processInstanceKey, final String type, final int index, final boolean again) {
    final long jobKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(type)
            .skip(index)
            .getFirst()
            .getKey();
    ENGINE.job().withKey(jobKey).withVariable("again", again).complete();
  }

  private static Record<CaseRecordValue> awaitCaseCreated(final long processInstanceKey) {
    return RecordingExporter.caseRecords(CaseIntent.CREATED)
        .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
        .getFirst();
  }

  private static Record<CaseStageRecordValue> awaitStage(
      final long processInstanceKey, final String elementId, final CaseStageIntent intent) {
    return RecordingExporter.caseStageRecords(intent)
        .valueFilter(
            value ->
                value.getProcessInstanceKey() == processInstanceKey
                    && value.getElementId().equals(elementId))
        .getFirst();
  }

  private static Record<ProcessInstanceRecordValue> awaitElement(
      final long processInstanceKey, final String elementId, final ProcessInstanceIntent intent) {
    return RecordingExporter.processInstanceRecords(intent)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst();
  }

  /**
   * The stage event and the lifecycle event of the stage's element instance are written in the same
   * processing step, the stage event after it.
   */
  private static void assertWrittenInSameStepAfter(
      final Record<?> stageEvent, final Record<?> lifecycleEvent) {
    assertThat(stageEvent.getSourceRecordPosition())
        .isEqualTo(lifecycleEvent.getSourceRecordPosition());
    assertThat(stageEvent.getPosition()).isGreaterThan(lifecycleEvent.getPosition());
  }

  /**
   * The stage is terminated in the same processing step as the case, and before it: applying {@code
   * CASE.TERMINATED} removes the stages from the state.
   */
  private static void assertBeforeCaseTerminated(
      final Record<CaseStageRecordValue> stageTerminated, final long processInstanceKey) {
    final var caseTerminated =
        RecordingExporter.caseRecords(CaseIntent.TERMINATED)
            .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
            .getFirst();
    assertThat(caseTerminated.getSourceRecordPosition())
        .isEqualTo(stageTerminated.getSourceRecordPosition());
    assertThat(caseTerminated.getPosition()).isGreaterThan(stageTerminated.getPosition());
  }

  /**
   * The stage records of the process instance in the order they are written, up to the end of the
   * instance.
   */
  private static List<Tuple> stageRecords(final long processInstanceKey) {
    return RecordingExporter.records()
        .limitToProcessInstance(processInstanceKey)
        .withValueType(ValueType.CASE_STAGE)
        .filter(
            record ->
                ((CaseStageRecordValue) record.getValue()).getProcessInstanceKey()
                    == processInstanceKey)
        .map(
            record ->
                tuple(
                    ((CaseStageRecordValue) record.getValue()).getElementId(), record.getIntent()))
        .toList();
  }

  private record DeployedAlternative(String processId, String signalName, String reviewType) {}
}
