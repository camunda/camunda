/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.activity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.CallActivityBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.JobKind;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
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

public final class CallActivityStubTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String STUB_JOB_TYPE_PREFIX = "io.camunda.zeebe:callActivityStub:";
  private static final String CALL_ACTIVITY_ID = "call";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();
  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Test
  public void shouldParkStubJobInsteadOfStartingChild() {
    // given a called process that is deployed, so the engine could start a real child
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        parentCalling(parentId, calledId, c -> {}),
        childWithServiceTask(calledId, helper.getJobType()));

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();

    // then
    final var stubJob = awaitStubJob(processInstanceKey);
    assertThat(stubJob.getValue())
        .returns(JobKind.CALL_ACTIVITY_STUB, JobRecordValue::getJobKind)
        .returns(STUB_JOB_TYPE_PREFIX + calledId, JobRecordValue::getType)
        .returns(1, JobRecordValue::getRetries)
        .returns(0, JobRecordValue::getPriority)
        .returns(CALL_ACTIVITY_ID, JobRecordValue::getElementId)
        .returns(BpmnElementType.CALL_ACTIVITY, JobRecordValue::getElementType)
        .returns(processInstanceKey, JobRecordValue::getProcessInstanceKey)
        .returns(processInstanceKey, JobRecordValue::getRootProcessInstanceKey);
    assertThat(stubJob.getValue().getCustomHeaders()).isEmpty();

    final var callActivity =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(CALL_ACTIVITY_ID)
            .getFirst();
    assertThat(callActivity.getKey()).isEqualTo(stubJob.getValue().getElementInstanceKey());

    // the stub job is only the first thing the engine writes, so read on until the instance ends
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();
    assertThat(
            RecordingExporter.processInstanceRecords()
                .limitToProcessInstanceTerminated()
                .withParentProcessInstanceKey(processInstanceKey)
                .exists())
        .describedAs("Expected no child process instance to be started")
        .isFalse();
  }

  @Test
  public void shouldStartRealChildWhenProcessIsNotListed() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var childId = Strings.newRandomValidBpmnId();
    final var childJobType = helper.getJobType();
    deploy(parentCalling(parentId, childId, c -> {}), childWithServiceTask(childId, childJobType));

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(Strings.newRandomValidBpmnId())
            .create();

    // then
    final var childJob =
        RecordingExporter.jobRecords(JobIntent.CREATED).withType(childJobType).getFirst();
    assertThat(stubJobsCreatedUpTo(childJob, processInstanceKey)).isEmpty();
  }

  @Test
  public void shouldStubListedProcessCalledFromRealChildAtAnyDepth() {
    // given a real, unlisted child that calls a listed, undeployed grandchild
    final var rootId = Strings.newRandomValidBpmnId();
    final var childId = Strings.newRandomValidBpmnId();
    final var grandchildId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(rootId, childId, c -> {}), parentCalling(childId, grandchildId, c -> {}));

    // when
    final long rootKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(rootId)
            .withRuntimeStubCallActivitiesInstruction(grandchildId)
            .create();

    // then
    final var stubJob = awaitStubJob(rootKey);
    final var childInstance =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withParentProcessInstanceKey(rootKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(stubJob.getValue())
        .returns(STUB_JOB_TYPE_PREFIX + grandchildId, JobRecordValue::getType)
        .returns(childInstance.getKey(), JobRecordValue::getProcessInstanceKey)
        .returns(rootKey, JobRecordValue::getRootProcessInstanceKey);
  }

  @Test
  public void shouldStubOnlyTheListedOfTwoCallActivities() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var listedId = Strings.newRandomValidBpmnId();
    final var realId = Strings.newRandomValidBpmnId();
    final var childJobType = helper.getJobType();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .parallelGateway("fork")
            .callActivity("call-listed", c -> c.zeebeProcessId(listedId))
            .endEvent("end-listed")
            .moveToNode("fork")
            .callActivity("call-real", c -> c.zeebeProcessId(realId))
            .endEvent("end-real")
            .done(),
        childWithServiceTask(realId, childJobType));

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(listedId)
            .create();

    // then
    final var stubJob = awaitStubJob(processInstanceKey);
    assertThat(stubJob.getValue())
        .returns("call-listed", JobRecordValue::getElementId)
        .returns(STUB_JOB_TYPE_PREFIX + listedId, JobRecordValue::getType);

    final var realChildJob =
        RecordingExporter.jobRecords(JobIntent.CREATED).withType(childJobType).getFirst();
    assertThat(stubJobsCreatedUpTo(realChildJob, processInstanceKey))
        .extracting(r -> r.getValue().getElementId())
        .doesNotContain("call-real");
  }

  @Test
  public void shouldParkStubJobForEveryParallelIteration() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        parentCalling(
            parentId,
            calledId,
            c -> c.multiInstance(m -> m.parallel().zeebeInputCollectionExpression("items"))));

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable("items", List.of(1, 2, 3))
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();
    awaitStubJob(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then one stub job per inner call activity instance, and none for the multi-instance body
    final var stubJobs =
        RecordingExporter.records()
            .limitToProcessInstance(processInstanceKey)
            .jobRecords()
            .withIntent(JobIntent.CREATED)
            .withJobKind(JobKind.CALL_ACTIVITY_STUB)
            .asList();
    final var innerCallActivityKeys =
        RecordingExporter.records()
            .limitToProcessInstance(processInstanceKey)
            .processInstanceRecords()
            .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withElementType(BpmnElementType.CALL_ACTIVITY)
            .asList()
            .stream()
            .map(Record::getKey)
            .toList();
    assertThat(innerCallActivityKeys).hasSize(3).doesNotHaveDuplicates();
    assertThat(stubJobs)
        .extracting(r -> r.getValue().getElementInstanceKey())
        .containsExactlyInAnyOrderElementsOf(innerCallActivityKeys);
    assertThat(stubJobs)
        .extracting(r -> r.getValue().getType())
        .containsOnly(STUB_JOB_TYPE_PREFIX + calledId);
  }

  @Test
  public void shouldParkStubJobForFirstSequentialIteration() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(
        parentCalling(
            parentId,
            calledId,
            c -> c.multiInstance(m -> m.sequential().zeebeInputCollectionExpression("items"))));
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable("items", List.of(1, 2, 3))
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();
    awaitStubJob(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then only the first iteration parked a stub job, later ones wait for a completed stub
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .jobRecords()
                .withIntent(JobIntent.CREATED)
                .withJobKind(JobKind.CALL_ACTIVITY_STUB)
                .count())
        .isEqualTo(1);
  }

  @Test
  public void shouldStubWhenResolvedProcessIdIsListed() {
    // given a call activity whose process id is only known at runtime
    final var parentId = Strings.newRandomValidBpmnId();
    final var listedId = Strings.newRandomValidBpmnId();
    final var realId = Strings.newRandomValidBpmnId();
    final var childJobType = helper.getJobType();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessIdExpression("processId"))
            .endEvent()
            .done(),
        childWithServiceTask(realId, childJobType));

    // when
    final long stubbedKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable("processId", listedId)
            .withRuntimeStubCallActivitiesInstruction(listedId)
            .create();
    final long realKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable("processId", realId)
            .withRuntimeStubCallActivitiesInstruction(listedId)
            .create();

    // then the resolved listed id is stubbed, a resolved unlisted id runs its child
    assertThat(awaitStubJob(stubbedKey).getValue().getType())
        .isEqualTo(STUB_JOB_TYPE_PREFIX + listedId);

    final var realChildJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withType(childJobType)
            .valueFilter(job -> job.getRootProcessInstanceKey() == realKey)
            .getFirst();
    assertThat(stubJobsCreatedUpTo(realChildJob, realKey)).isEmpty();
  }

  @Test
  public void shouldRaiseSameIncidentWhenProcessIdExpressionFails() {
    // given a process id expression that resolves to a number
    final var parentId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessIdExpression("processId"))
            .endEvent()
            .done());

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable("processId", 42)
            .withRuntimeStubCallActivitiesInstruction("any-process")
            .create();

    // then
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue().getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(stubJobsCreatedUpTo(incident, processInstanceKey)).isEmpty();
  }

  @Test
  public void shouldParkStubJobOnlyAfterIncidentOfFailedBoundarySubscriptionIsResolved() {
    // given a message boundary event whose correlation key variable is missing
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    final var messageName = helper.getMessageName();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessId(calledId))
            .boundaryEvent("boundary")
            .message(m -> m.name(messageName).zeebeCorrelationKeyExpression("key"))
            .endEvent()
            .done());

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();

    // then the subscription fails before the call activity is activated and before a stub job
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue())
        .returns(ErrorType.EXTRACT_VALUE_ERROR, IncidentRecordValue::getErrorType)
        .returns(CALL_ACTIVITY_ID, IncidentRecordValue::getElementId);
    assertThat(stubJobsCreatedUpTo(incident, processInstanceKey)).isEmpty();
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == incident.getPosition())
                .processInstanceRecords()
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementId(CALL_ACTIVITY_ID)
                .exists())
        .describedAs("Expected the call activity not to be activated while the incident is open")
        .isFalse();

    // when the variable is provided and the incident is resolved
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Map.of("key", "key-1")).update();
    ENGINE.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();

    // then exactly one stub job is parked
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withJobKind(JobKind.CALL_ACTIVITY_STUB)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .jobRecords()
                .withIntent(JobIntent.CREATED)
                .withJobKind(JobKind.CALL_ACTIVITY_STUB)
                .count())
        .isEqualTo(1);
  }

  @Test
  public void shouldCancelStubJobWhenProcessInstanceIsCancelled() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();
    final var stubJob = awaitStubJob(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertStubJobCanceledAndCallActivityTerminated(stubJob, processInstanceKey);
  }

  @Test
  public void shouldCancelOnlyTheStubJobWhenStubbedAndRealCallActivitiesAreCancelled() {
    // given a stubbed call activity and a real one with a running child, side by side
    final var parentId = Strings.newRandomValidBpmnId();
    final var listedId = Strings.newRandomValidBpmnId();
    final var realId = Strings.newRandomValidBpmnId();
    final var childJobType = helper.getJobType();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .parallelGateway("fork")
            .callActivity("call-listed", c -> c.zeebeProcessId(listedId))
            .endEvent("end-listed")
            .moveToNode("fork")
            .callActivity("call-real", c -> c.zeebeProcessId(realId))
            .endEvent("end-real")
            .done(),
        childWithServiceTask(realId, childJobType));
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(listedId)
            .create();
    final var stubJob = awaitStubJob(processInstanceKey);
    RecordingExporter.jobRecords(JobIntent.CREATED).withType(childJobType).await();
    final var realCallActivity =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("call-real")
            .getFirst();

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then the stub job is canceled and the real child terminates, but the real call activity
    // never had a job to cancel
    final var canceledJobs =
        RecordingExporter.records()
            .limitToProcessInstance(processInstanceKey)
            .jobRecords()
            .withIntent(JobIntent.CANCELED)
            .asList();
    assertThat(canceledJobs).extracting(Record::getKey).contains(stubJob.getKey());
    assertThat(canceledJobs)
        .extracting(r -> r.getValue().getElementInstanceKey())
        .doesNotContain(realCallActivity.getKey());
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .processInstanceRecords()
                .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                .withElementType(BpmnElementType.PROCESS)
                .withParentProcessInstanceKey(processInstanceKey)
                .exists())
        .describedAs("Expected the real child process instance to be terminated")
        .isTrue();
  }

  @Test
  public void shouldCancelStubJobWhenInterruptingBoundaryEventIsTriggered() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    final var messageName = helper.getMessageName();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessId(calledId))
            .boundaryEvent("boundary")
            .message(m -> m.name(messageName).zeebeCorrelationKeyExpression("key"))
            .endEvent()
            .done());
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable("key", "key-1")
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();
    final var stubJob = awaitStubJob(processInstanceKey);
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE.message().withName(messageName).withCorrelationKey("key-1").publish();

    // then
    assertStubJobCanceledAndCallActivityTerminated(stubJob, processInstanceKey);
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementId("boundary")
                .exists())
        .describedAs("Expected the boundary event to be activated")
        .isTrue();
  }

  @Test
  public void shouldCancelStubJobWhenCallActivityIsTerminatedByModification() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId, c -> {}));
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();
    final var stubJob = awaitStubJob(processInstanceKey);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElement(stubJob.getValue().getElementInstanceKey())
        .modify();

    // then
    assertStubJobCanceledAndCallActivityTerminated(stubJob, processInstanceKey);
  }

  @Test
  public void shouldParkStubJobAfterStartExecutionListener() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    final var listenerType = helper.getStartExecutionListenerType();
    deploy(parentCalling(parentId, calledId, c -> c.zeebeStartExecutionListener(listenerType)));
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then the stub job is parked after the listener job, and cancelling cancels it
    final var listenerCompleted =
        RecordingExporter.jobRecords(JobIntent.COMPLETED).withType(listenerType).getFirst();
    final var stubJob = awaitStubJob(processInstanceKey);
    assertThat(stubJob.getPosition()).isGreaterThan(listenerCompleted.getPosition());

    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();
    assertStubJobCanceledAndCallActivityTerminated(stubJob, processInstanceKey);
  }

  private static void deploy(final BpmnModelInstance... models) {
    final var deployment = ENGINE.deployment();
    for (final var model : models) {
      deployment.withXmlResource(Strings.newRandomValidBpmnId() + ".bpmn", model);
    }
    deployment.deploy();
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
        .endEvent()
        .done();
  }

  private static BpmnModelInstance childWithServiceTask(
      final String processId, final String jobType) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .serviceTask("task", t -> t.zeebeJobType(jobType))
        .endEvent()
        .done();
  }

  /**
   * Returns the first stub job, incident or real child start of a listed process created in the
   * process instance tree and fails unless it is a stub job, so a missing stub does not end in a
   * timeout.
   */
  private static Record<JobRecordValue> awaitStubJob(final long rootProcessInstanceKey) {
    final var listedProcessIds =
        RecordingExporter.processInstanceCreationRecords()
            .withIntent(ProcessInstanceCreationIntent.CREATED)
            .withInstanceKey(rootProcessInstanceKey)
            .getFirst()
            .getValue()
            .getRuntimeInstructions()
            .stream()
            .flatMap(instruction -> instruction.getBpmnProcessIds().stream())
            .toList();
    final Record<?> firstOutcome =
        RecordingExporter.records()
            .filter(r -> isStubOutcomeInTree(r, rootProcessInstanceKey, listedProcessIds))
            .getFirst();
    assertThat(firstOutcome.getValue())
        .describedAs("Expected the call activity to park a stub job, but got the first outcome")
        .isInstanceOf(JobRecordValue.class);
    return RecordingExporter.jobRecords(JobIntent.CREATED)
        .withRecordKey(firstOutcome.getKey())
        .getFirst();
  }

  private static boolean isStubOutcomeInTree(
      final Record<RecordValue> record, final long rootKey, final List<String> listedProcessIds) {
    if (record.getValue() instanceof final JobRecordValue job) {
      return record.getIntent() == JobIntent.CREATED
          && job.getJobKind() == JobKind.CALL_ACTIVITY_STUB
          && job.getRootProcessInstanceKey() == rootKey;
    }
    if (record.getValue() instanceof final IncidentRecordValue incident) {
      return record.getIntent() == IncidentIntent.CREATED
          && incident.getRootProcessInstanceKey() == rootKey;
    }
    if (record.getValue() instanceof final ProcessInstanceRecordValue instance) {
      return record.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATING
          && instance.getBpmnElementType() == BpmnElementType.PROCESS
          && instance.getRootProcessInstanceKey() == rootKey
          && instance.getParentProcessInstanceKey() > 0
          && listedProcessIds.contains(instance.getBpmnProcessId());
    }
    return false;
  }

  private static List<Record<JobRecordValue>> stubJobsCreatedUpTo(
      final Record<?> marker, final long rootProcessInstanceKey) {
    return RecordingExporter.records()
        .limit(r -> r.getPosition() == marker.getPosition())
        .jobRecords()
        .withIntent(JobIntent.CREATED)
        .withJobKind(JobKind.CALL_ACTIVITY_STUB)
        .valueFilter(job -> job.getRootProcessInstanceKey() == rootProcessInstanceKey)
        .asList();
  }

  private static void assertStubJobCanceledAndCallActivityTerminated(
      final Record<JobRecordValue> stubJob, final long processInstanceKey) {
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .jobRecords()
                .withIntent(JobIntent.CANCELED)
                .withRecordKey(stubJob.getKey())
                .exists())
        .describedAs("Expected the stub job to be canceled before the process instance ended")
        .isTrue();
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .processInstanceRecords()
                .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                .withElementId(CALL_ACTIVITY_ID)
                .exists())
        .describedAs("Expected the call activity to be terminated")
        .isTrue();
  }
}
