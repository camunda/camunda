/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Verifies that suspending and resuming the root process instance of a case writes {@code
 * CASE.SUSPENDED} and {@code CASE.RESUMED} in the same processing step, and that the stored case
 * carries the matching state for every later case event.
 */
public final class CaseSuspensionTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String TITLE_VARIABLE = "loanTitle";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldWriteCaseSuspendedWhenProcessInstanceIsSuspended() {
    // given
    final var processId = deployCaseProcess();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "suspended case")
            .create();
    final var created = awaitCase(processInstanceKey, CaseIntent.CREATED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();

    // then
    final var processInstanceSuspended =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.SUSPENDED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final var caseSuspended = awaitCase(processInstanceKey, CaseIntent.SUSPENDED);

    assertThat(caseSuspended.getKey()).isEqualTo(created.getValue().getCaseKey());
    assertThat(caseSuspended.getValue().getState()).isEqualTo(CaseLifecycleState.SUSPENDED);
    assertThat(caseSuspended.getSourceRecordPosition())
        .isEqualTo(processInstanceSuspended.getSourceRecordPosition());
    assertThat(ImmutableCaseRecordValue.copyOf(caseSuspended.getValue()))
        .isEqualTo(
            ImmutableCaseRecordValue.copyOf(created.getValue())
                .withState(CaseLifecycleState.SUSPENDED));
  }

  @Test
  public void shouldWriteCaseResumedWhenProcessInstanceIsResumed() {
    // given
    final var processId = deployCaseProcess();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "resumed case")
            .create();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();
    awaitCase(processInstanceKey, CaseIntent.SUSPENDED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume();

    // then
    final var processInstanceResumed =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.RESUMED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final var caseResumed = awaitCase(processInstanceKey, CaseIntent.RESUMED);

    assertThat(caseResumed.getValue().getState()).isEqualTo(CaseLifecycleState.ACTIVE);
    assertThat(caseResumed.getSourceRecordPosition())
        .isEqualTo(processInstanceResumed.getSourceRecordPosition());

    // completing the job ends the process, which bounds the stream: exactly one CASE.RESUMED
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .withValueType(ValueType.CASE)
                .withIntent(CaseIntent.RESUMED)
                .asList())
        .hasSize(1);
  }

  @Test
  public void shouldCarrySuspendedStateInLaterCaseEvents() {
    // given
    final var processId = deployCaseProcess();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    awaitCase(processInstanceKey, CaseIntent.CREATED);
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();
    awaitCase(processInstanceKey, CaseIntent.SUSPENDED);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .businessIdAssignment()
        .withBusinessId(Strings.newRandomValidBpmnId())
        .assign();

    // then
    final var assigned = awaitCase(processInstanceKey, CaseIntent.BUSINESS_ID_ASSIGNED);
    assertThat(assigned.getValue().getState()).isEqualTo(CaseLifecycleState.SUSPENDED);
  }

  @Test
  public void shouldNotWriteCaseStageRecordsOnSuspendAndResume() {
    // given
    final var processId = deployCaseProcess();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    awaitCase(processInstanceKey, CaseIntent.CREATED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume();
    // completing the job bounds the stream, so that a late stage record would be seen
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();

    // then
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .withValueType(ValueType.CASE_STAGE)
                .asList())
        .extracting(Record::getIntent)
        // only the stage's own lifecycle; suspend and resume add nothing
        .containsExactly(
            CaseStageIntent.CREATED, CaseStageIntent.ACTIVATED, CaseStageIntent.COMPLETED);
  }

  @Test
  public void shouldNotWriteCaseRecordsForInstanceWithoutCase() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", task -> task.zeebeJobType(processId))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume();
    // completing the job bounds the stream, so that a late case record would be seen
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .withValueTypes(ValueType.CASE, ValueType.CASE_STAGE)
                .asList())
        .isEmpty();
  }

  @Test
  public void shouldWriteCaseResumedOnceWhenInstanceEndsWhileResuming() {
    // given - a parked job on one branch, a timer leading to a terminate end event on the other
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase("=" + TITLE_VARIABLE)
                .startEvent()
                .parallelGateway("fork")
                .serviceTask("task", t -> t.zeebeJobType(Strings.newRandomValidBpmnId()))
                .endEvent()
                .moveToNode("fork")
                .intermediateCatchEvent("timer", c -> c.timerWithDuration("PT1S"))
                .endEvent("terminate", e -> e.terminate())
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "ending case")
            .create();
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();
    // the timer becomes due while suspended and is drained when the instance resumes
    ENGINE.increaseTime(Duration.ofSeconds(1));
    RecordingExporter.timerRecords(TimerIntent.SUSPENDED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume();

    // then
    final var processEnd =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == processEnd.getPosition())
                .withValueType(ValueType.CASE)
                .asList())
        .extracting(Record::getIntent)
        .containsExactly(CaseIntent.CREATED, CaseIntent.SUSPENDED, CaseIntent.RESUMED);
  }

  @Test
  public void shouldKeepCaseSuspendedWhenSuspendedInstanceIsCancelled() {
    // given
    final var processId = deployCaseProcess();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();
    awaitCase(processInstanceKey, CaseIntent.SUSPENDED);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then - cancelling does not resume the instance, so no CASE.RESUMED; the final case event
    // belongs to the case end (not part of this change)
    final var processEnd =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == processEnd.getPosition())
                .withValueType(ValueType.CASE)
                .asList())
        .extracting(Record::getIntent)
        .containsExactly(CaseIntent.CREATED, CaseIntent.SUSPENDED);
  }

  /**
   * Deploys a case-marked process with the stage {@code stage-a} that waits at a service task (job
   * type = process id) after the stage.
   */
  private static String deployCaseProcess() {
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .zeebeCase("=" + TITLE_VARIABLE)
                .startEvent()
                .subProcess(
                    "stage-a",
                    stage ->
                        stage
                            .name("Stage A")
                            .zeebeStage()
                            .embeddedSubProcess()
                            .startEvent()
                            .endEvent())
                .serviceTask("task", task -> task.zeebeJobType(processId))
                .endEvent()
                .done())
        .deploy();
    return processId;
  }

  private static Record<CaseRecordValue> awaitCase(
      final long processInstanceKey, final CaseIntent intent) {
    return RecordingExporter.caseRecords(intent)
        .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
        .getFirst();
  }
}
