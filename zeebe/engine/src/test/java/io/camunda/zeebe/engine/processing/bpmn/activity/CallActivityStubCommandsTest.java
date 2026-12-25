/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.CallActivityBuilder;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.JobKind;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks that completing, failing, throwing an error from and activating a stub job of a call
 * activity has the same effect as the corresponding outcome of the real child process instance.
 */
public final class CallActivityStubCommandsTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String STUB_JOB_TYPE_PREFIX = "io.camunda.zeebe:callActivityStub:";
  private static final String CALL_ACTIVITY_ID = "call";
  private static final String ERROR_CODE = "ERR";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();
  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Test
  public void shouldCatchErrorThrownByStubJobWithBoundaryEvent() {
    // given a call activity with an error boundary event
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessId(calledId))
            .endEvent("end")
            .moveToActivity(CALL_ACTIVITY_ID)
            .boundaryEvent("boundary", b -> b.error(ERROR_CODE))
            .endEvent("boundary-end")
            .done());
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    final var thrown =
        ENGINE.job().withKey(stubJob.getKey()).withErrorCode(ERROR_CODE).throwError();

    // then the error is thrown for the stub job
    assertErrorThrown(thrown);

    // and the process continues on the boundary path
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .asList())
        .extracting(r -> tuple(r.getValue().getElementId(), r.getIntent()))
        .containsSubsequence(
            tuple(CALL_ACTIVITY_ID, ProcessInstanceIntent.ELEMENT_TERMINATED),
            tuple("boundary", ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple("boundary-end", ProcessInstanceIntent.ELEMENT_COMPLETED))
        .doesNotContain(tuple("end", ProcessInstanceIntent.ELEMENT_ACTIVATED));
  }

  @Test
  public void shouldCatchErrorThrownByStubJobWithErrorEventSubprocess() {
    // given a call activity in a process with an error event subprocess
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .eventSubProcess(
                "handler",
                s ->
                    s.startEvent("handler-start")
                        .error(ERROR_CODE)
                        .interrupting(true)
                        .endEvent("handler-end"))
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessId(calledId))
            .endEvent("end")
            .done());
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    final var thrown =
        ENGINE.job().withKey(stubJob.getKey()).withErrorCode(ERROR_CODE).throwError();

    // then the error is thrown for the stub job
    assertErrorThrown(thrown);

    // and the process continues in the event subprocess
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .asList())
        .extracting(r -> tuple(r.getValue().getElementId(), r.getIntent()))
        .containsSubsequence(
            tuple(CALL_ACTIVITY_ID, ProcessInstanceIntent.ELEMENT_TERMINATED),
            tuple("handler-start", ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple("handler-end", ProcessInstanceIntent.ELEMENT_COMPLETED))
        .doesNotContain(tuple("end", ProcessInstanceIntent.ELEMENT_ACTIVATED));
  }

  @Test
  public void shouldWriteVariablesThrownWithStubErrorToBoundaryEvent() {
    // given a call activity with an error boundary event
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessId(calledId))
            .endEvent("end")
            .moveToActivity(CALL_ACTIVITY_ID)
            .boundaryEvent("boundary", b -> b.error(ERROR_CODE))
            .endEvent("boundary-end")
            .done());
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE
        .job()
        .withKey(stubJob.getKey())
        .withErrorCode(ERROR_CODE)
        .withVariable("x", 1)
        .throwError();

    // then the variable is written to the scope of the boundary event that caught the error
    final long boundaryKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("boundary")
            .getFirst()
            .getKey();
    assertThat(variableRecords(processInstanceKey))
        .extracting(
            r -> r.getValue().getName(),
            r -> r.getValue().getScopeKey(),
            r -> r.getValue().getSource().getType())
        .containsExactly(tuple("x", boundaryKey, VariableOperationType.JOB_ERROR));
  }

  @Test
  public void shouldRaiseIncidentOnCallActivityWhenStubErrorIsNotCaught() {
    // given a call activity without any error catch event
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    final var thrown =
        ENGINE.job().withKey(stubJob.getKey()).withErrorCode(ERROR_CODE).throwError();

    // then the incident is raised on the call activity
    assertErrorThrown(thrown);
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue())
        .returns(ErrorType.UNHANDLED_ERROR_EVENT, IncidentRecordValue::getErrorType)
        .returns(stubJob.getKey(), IncidentRecordValue::getJobKey)
        .returns(
            stubJob.getValue().getElementInstanceKey(), IncidentRecordValue::getElementInstanceKey)
        .returns(CALL_ACTIVITY_ID, IncidentRecordValue::getElementId);
  }

  @Test
  public void shouldCompleteCallActivityWhenStubJobCompletes() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE.job().withKey(stubJob.getKey()).complete();

    // then the call activity completes and the process continues on its outgoing flow
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .asList())
        .extracting(r -> r.getValue().getElementId())
        .containsSubsequence(CALL_ACTIVITY_ID, "end", parentId);
  }

  @Test
  public void shouldApplyOutputMappingsToStubCompletionVariables() {
    // given a call activity that maps a child variable to a differently named variable
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> c.zeebeOutputExpression("raw", "mapped")));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE.job().withKey(stubJob.getKey()).withVariable("raw", 1).complete();

    // then the mapped result reaches the process and the raw variable stays on the call activity
    final long callKey = stubJob.getValue().getElementInstanceKey();
    assertThat(variableRecords(processInstanceKey))
        .extracting(r -> r.getValue().getName(), r -> r.getValue().getScopeKey())
        .containsExactlyInAnyOrder(tuple("raw", callKey), tuple("mapped", processInstanceKey));
  }

  @Test
  public void shouldKeepStubCompletionVariablesLocalWithoutPropagation() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> c.zeebePropagateAllChildVariables(false)));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE.job().withKey(stubJob.getKey()).withVariable("raw", 1).complete();

    // then the variable stays on the call activity
    final long callKey = stubJob.getValue().getElementInstanceKey();
    assertThat(variableRecords(processInstanceKey))
        .extracting(r -> r.getValue().getName(), r -> r.getValue().getScopeKey())
        .containsExactly(tuple("raw", callKey));
  }

  @Test
  public void shouldMergeStubCompletionVariablesIntoParentByDefault() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE.job().withKey(stubJob.getKey()).withVariable("raw", 1).complete();

    // then the variable is merged into the process instance
    assertThat(variableRecords(processInstanceKey))
        .extracting(r -> r.getValue().getName(), r -> r.getValue().getScopeKey())
        .containsExactly(tuple("raw", processInstanceKey));
  }

  @Test
  public void shouldSourceStubCompletionVariablesFromCallActivityOutput() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();
    final long callKey = stubJob.getValue().getElementInstanceKey();

    // when
    ENGINE.job().withKey(stubJob.getKey()).withVariable("raw", 1).complete();

    // then the call activity is the causing element, as it is for the variables of a real child
    assertThat(variableRecords(processInstanceKey))
        .filteredOn(r -> r.getValue().getScopeKey() == processInstanceKey)
        .extracting(
            r -> r.getValue().getSource().getType(),
            r -> r.getValue().getSource().getElementInstanceKey(),
            r -> r.getValue().getSource().getElementId())
        .containsExactly(
            tuple(VariableOperationType.CALL_ACTIVITY_OUTPUT, callKey, CALL_ACTIVITY_ID));
  }

  @Test
  public void shouldCompleteParallelMultiInstanceCallActivityWhenAllStubJobsComplete() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        parentCalling(
            parentId,
            calledId,
            c ->
                c.zeebeOutputExpression("raw", "result")
                    .multiInstance(
                        m ->
                            m.parallel()
                                .zeebeInputCollectionExpression("items")
                                .zeebeOutputElementExpression("result")
                                .zeebeOutputCollection("results"))));
    final long processInstanceKey =
        createWithStub(parentId, calledId, Map.of("items", List.of("a", "b", "c")));
    final var stubJobs = awaitStubJobs(processInstanceKey, 3);

    // when each stub job returns its iteration number
    for (int i = 0; i < stubJobs.size(); i++) {
      ENGINE.job().withKey(stubJobs.get(i).getKey()).withVariable("raw", i + 1).complete();
    }

    // then the body completes with the output collection in iteration order
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
                .exists())
        .describedAs("Expected the multi-instance body to complete")
        .isTrue();
    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withName("results")
                .withScopeKey(processInstanceKey)
                .asList())
        .extracting(r -> r.getValue().getValue())
        .containsExactly("[1,2,3]");
  }

  @Test
  public void shouldParkNextStubJobWhenSequentialIterationCompletes() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        parentCalling(
            parentId,
            calledId,
            c -> c.multiInstance(m -> m.sequential().zeebeInputCollectionExpression("items"))));
    final long processInstanceKey =
        createWithStub(parentId, calledId, Map.of("items", List.of("a", "b")));
    final var firstStubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE.job().withKey(firstStubJob.getKey()).complete();

    // then the next iteration parks its own stub job
    final var stubJobs = awaitStubJobs(processInstanceKey, 2);
    final var secondStubJob = stubJobs.get(1);
    assertThat(secondStubJob.getKey()).isNotEqualTo(firstStubJob.getKey());
    assertThat(secondStubJob.getValue().getElementInstanceKey())
        .isNotEqualTo(firstStubJob.getValue().getElementInstanceKey());
    assertThat(secondStubJob.getValue().getType()).isEqualTo(STUB_JOB_TYPE_PREFIX + calledId);

    // and completing the last stub job completes the process
    ENGINE.job().withKey(secondStubJob.getKey()).complete();
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .describedAs("Expected the process instance to complete")
        .isTrue();
  }

  @Test
  public void shouldRaiseJobIncidentWhenStubJobFailsWithoutRetries() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();
    final var stubType = STUB_JOB_TYPE_PREFIX + calledId;
    final var activated = ENGINE.jobs().withType(stubType).activate();
    assertThat(activated.getValue().getJobKeys()).containsExactly(stubJob.getKey());

    // when
    ENGINE.job().withKey(stubJob.getKey()).withRetries(0).fail();

    // then the incident is raised on the call activity
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue())
        .returns(ErrorType.JOB_NO_RETRIES, IncidentRecordValue::getErrorType)
        .returns(stubJob.getKey(), IncidentRecordValue::getJobKey)
        .returns(
            stubJob.getValue().getElementInstanceKey(), IncidentRecordValue::getElementInstanceKey)
        .returns(CALL_ACTIVITY_ID, IncidentRecordValue::getElementId);

    // when the retries are updated and the incident is resolved
    ENGINE.job().withKey(stubJob.getKey()).withRetries(1).updateRetries();
    ENGINE.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();

    // then the stub job can be activated again
    final var batch = ENGINE.jobs().withType(stubType).activate();
    assertThat(batch.getValue().getJobKeys()).containsExactly(stubJob.getKey());
  }

  @Test
  public void shouldActivateStubJobWithVariablesVisibleToCallActivity() {
    // given a variable of the process, one that the fetch filter leaves out, and an input mapping
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> c.zeebeInputExpression("shared + 1", "mapped")));
    final long processInstanceKey =
        createWithStub(parentId, calledId, Map.of("shared", 1, "ignored", 2));
    awaitStubJobs(processInstanceKey, 1);

    // when
    final var batch =
        ENGINE
            .jobs()
            .withType(STUB_JOB_TYPE_PREFIX + calledId)
            .withFetchVariables("shared", "mapped")
            .activate();

    // then
    final var activatedJob = batch.getValue().getJobs().getFirst();
    assertThat(activatedJob.getJobKind()).isEqualTo(JobKind.CALL_ACTIVITY_STUB);
    assertThat(activatedJob.getElementType()).isEqualTo(BpmnElementType.CALL_ACTIVITY);
    assertThat(activatedJob.getVariables()).isEqualTo(Map.of("shared", 1, "mapped", 2));
  }

  @Test
  public void shouldRunEndExecutionListenerAfterStubJobCompletes() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    final var listenerType = helper.getEndExecutionListenerType();
    deploy(parentCalling(parentId, calledId, c -> c.zeebeEndExecutionListener(listenerType)));
    final long processInstanceKey = createWithStub(parentId, calledId, Map.of());
    final var stubJob = awaitStubJobs(processInstanceKey, 1).getFirst();

    // when
    ENGINE.job().withKey(stubJob.getKey()).complete();
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then the listener job is created after the stub job completes, and the call activity
    // completes only after the listener job does
    final var stubCompleted =
        RecordingExporter.jobRecords(JobIntent.COMPLETED)
            .withRecordKey(stubJob.getKey())
            .getFirst();
    final var listenerCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED).withType(listenerType).getFirst();
    final var listenerCompleted =
        RecordingExporter.jobRecords(JobIntent.COMPLETED).withType(listenerType).getFirst();
    final var callActivityCompleted =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(CALL_ACTIVITY_ID)
            .getFirst();
    assertThat(listenerCreated.getValue().getJobKind()).isEqualTo(JobKind.EXECUTION_LISTENER);
    assertThat(listenerCreated.getPosition()).isGreaterThan(stubCompleted.getPosition());
    assertThat(callActivityCompleted.getPosition()).isGreaterThan(listenerCompleted.getPosition());
  }

  private static void assertErrorThrown(final Record<JobRecordValue> thrown) {
    assertThat(thrown.getRecordType())
        .describedAs("Expected the throw error command to be accepted, rejection: %s", thrown)
        .isEqualTo(RecordType.EVENT);
    Assertions.assertThat(thrown).hasIntent(JobIntent.ERROR_THROWN);
  }

  private static void deploy(final BpmnModelInstance model) {
    ENGINE.deployment().withXmlResource(Strings.newRandomValidBpmnId() + ".bpmn", model).deploy();
  }

  private static BpmnModelInstance parentCalling(
      final String processId,
      final String calledProcessId,
      final Consumer<CallActivityBuilder> callActivityConfig) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .callActivity(
            CALL_ACTIVITY_ID,
            c -> {
              c.zeebeProcessId(calledProcessId);
              callActivityConfig.accept(c);
            })
        .endEvent("end")
        .done();
  }

  private static long createWithStub(
      final String parentId, final String calledId, final Map<String, Object> variables) {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(parentId)
        .withVariables(variables)
        .withRuntimeStubCallActivitiesInstruction(calledId)
        .create();
  }

  private static List<Record<JobRecordValue>> awaitStubJobs(
      final long processInstanceKey, final int count) {
    return RecordingExporter.jobRecords(JobIntent.CREATED)
        .withJobKind(JobKind.CALL_ACTIVITY_STUB)
        .withProcessInstanceKey(processInstanceKey)
        .limit(count)
        .asList();
  }

  private static List<Record<VariableRecordValue>> variableRecords(final long processInstanceKey) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .withIntent(VariableIntent.CREATED)
        .asList();
  }
}
