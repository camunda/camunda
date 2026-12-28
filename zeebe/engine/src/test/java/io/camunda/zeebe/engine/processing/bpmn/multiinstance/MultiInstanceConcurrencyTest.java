/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import static io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceBatchActivateProcessor.PARENT_NOT_ACTIVE_ERROR_MESSAGE;
import static io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceBatchActivateProcessor.PARENT_NOT_FOUND_ERROR_MESSAGE;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_COMPLETED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_TERMINATED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.engine.util.Records;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.AbstractFlowNodeBuilder;
import io.camunda.zeebe.model.bpmn.builder.EndEventBuilder;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class MultiInstanceConcurrencyTest {
  @ClassRule
  public static final EngineRule ENGINE = EngineRule.singlePartition().maxCommandsInBatch(1);

  private static final String PROCESS_ID = "processId";
  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Test
  public void shouldRejectPiBatchActivateWhenBodyIsTerminated() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(PROCESS_ID)
                .startEvent()
                .serviceTask("serviceTask1", t -> t.zeebeJobType("jobType1"))
                .sequenceFlowId("task1-to-task2")
                .serviceTask("serviceTask2", t -> t.zeebeJobType("jobType2"))
                .multiInstance(
                    mi ->
                        mi.zeebeInputCollectionExpression("[1,2,3]")
                            .zeebeInputElement("item")
                            .parallel())
                .endEvent()
                .done())
        .deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    final var serviceTask =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .getFirst();
    final var task1Job =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final var procDefKey = serviceTask.getValue().getProcessDefinitionKey();
    final ProcessInstanceRecord sequenceFlow =
        Records.processInstance(processInstanceKey, PROCESS_ID)
            .setBpmnElementType(BpmnElementType.SEQUENCE_FLOW)
            .setElementId("task1-to-task2")
            .setFlowScopeKey(processInstanceKey)
            .setProcessDefinitionKey(procDefKey);
    final var multiInstance =
        Records.processInstance(processInstanceKey, PROCESS_ID)
            .setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .setElementId("serviceTask2")
            .setFlowScopeKey(processInstanceKey)
            .setProcessDefinitionKey(procDefKey);

    // when
    ENGINE.stop();
    RecordingExporter.reset();
    final var multiInstanceKey = task1Job.getKey() + 10000;
    final var batchActivateKey = multiInstanceKey + 1;
    // We need to ensure that the multi-instance body is terminated before we try to activate the
    // first batch. In order to achieve we have to write our events and commands manually. If we
    // don't do this the test won't be deterministic.
    ENGINE.writeRecords(
        RecordToWrite.event().key(task1Job.getKey()).job(JobIntent.COMPLETED, task1Job.getValue()),
        RecordToWrite.event()
            .key(serviceTask.getKey())
            .processInstance(ProcessInstanceIntent.ELEMENT_COMPLETING, serviceTask.getValue()),
        RecordToWrite.event()
            .key(serviceTask.getKey())
            .processInstance(ProcessInstanceIntent.ELEMENT_COMPLETED, serviceTask.getValue()),
        RecordToWrite.event()
            .key(-1L)
            .processInstance(ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN, sequenceFlow),
        RecordToWrite.event()
            .key(multiInstanceKey)
            .processInstance(ProcessInstanceIntent.ELEMENT_ACTIVATING, multiInstance),
        RecordToWrite.event()
            .key(multiInstanceKey)
            .processInstance(ProcessInstanceIntent.ELEMENT_ACTIVATED, multiInstance),
        RecordToWrite.command()
            .key(multiInstanceKey)
            .processInstance(ProcessInstanceIntent.TERMINATE_ELEMENT, multiInstance),
        RecordToWrite.command()
            .key(batchActivateKey)
            .processInstanceBatch(
                ProcessInstanceBatchIntent.ACTIVATE,
                Records.processInstanceBatch(processInstanceKey, multiInstanceKey)));
    ENGINE.start();

    // then
    assertThat(
            RecordingExporter.processInstanceBatchRecords(ProcessInstanceBatchIntent.ACTIVATE)
                .onlyCommandRejections()
                .withProcessInstanceKey(processInstanceKey)
                .withRecordKey(batchActivateKey)
                .getFirst()
                .getRejectionReason())
        .isEqualTo(PARENT_NOT_FOUND_ERROR_MESSAGE.formatted(multiInstanceKey));
  }

  @Test
  public void shouldRejectPiBatchActivateWhenBodyIsNotActivated() {
    // given
    final var processId = helper.getBpmnProcessId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("serviceTask1", t -> t.zeebeJobType(helper.getJobType()))
                .serviceTask("serviceTask2", t -> t.zeebeJobType(helper.getJobType() + "2"))
                .multiInstance(
                    mi ->
                        mi.zeebeInputCollectionExpression("[1,2,3]")
                            .zeebeInputElement("item")
                            .parallel())
                .endEvent()
                .done())
        .deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final var serviceTask =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .getFirst();
    final var task1Job =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final var multiInstance =
        Records.processInstance(processInstanceKey, processId)
            .setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .setElementId("serviceTask2")
            .setFlowScopeKey(processInstanceKey)
            .setProcessDefinitionKey(serviceTask.getValue().getProcessDefinitionKey());
    final var multiInstanceKey = task1Job.getKey() + 10000;
    final var batchActivateKey = multiInstanceKey + 1;

    // when
    // The body only reaches ELEMENT_ACTIVATING, so it exists but is not ELEMENT_ACTIVATED.
    ENGINE.stop();
    RecordingExporter.reset();
    ENGINE.writeRecords(
        RecordToWrite.event()
            .key(multiInstanceKey)
            .processInstance(ProcessInstanceIntent.ELEMENT_ACTIVATING, multiInstance),
        RecordToWrite.command()
            .key(batchActivateKey)
            .processInstanceBatch(
                ProcessInstanceBatchIntent.ACTIVATE,
                Records.processInstanceBatch(processInstanceKey, multiInstanceKey)));
    ENGINE.start();

    // then
    assertThat(
            RecordingExporter.processInstanceBatchRecords(ProcessInstanceBatchIntent.ACTIVATE)
                .onlyCommandRejections()
                .withProcessInstanceKey(processInstanceKey)
                .withRecordKey(batchActivateKey)
                .getFirst()
                .getRejectionReason())
        .isEqualTo(
            PARENT_NOT_ACTIVE_ERROR_MESSAGE.formatted(
                multiInstanceKey, ProcessInstanceIntent.ELEMENT_ACTIVATING));
    final List<Record<?>> furtherBatchCommands =
        RecordingExporter.expectNoMatchingRecords(
            stream ->
                stream
                    .onlyCommands()
                    .filter(r -> r.getIntent() == ProcessInstanceBatchIntent.ACTIVATE)
                    .filter(r -> r.getKey() > batchActivateKey)
                    .collect(Collectors.toList()));
    assertThat(furtherBatchCommands)
        .describedAs("the chain stops: no further batch ACTIVATE command is written")
        .isEmpty();
  }

  @Test
  public void shouldNotLeaveIterationActivatedWhenCompletionConditionIsMetDuringActivation() {
    // given
    final var processId = helper.getBpmnProcessId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .manualTask("task")
                .multiInstance(
                    mi ->
                        mi.zeebeInputCollectionExpression("[1, 2]")
                            .zeebeInputElement("item")
                            .parallel()
                            .completionCondition("= numberOfCompletedInstances >= 1"))
                .endEvent()
                .done())
        .deploy();

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final var records =
        RecordingExporter.processInstanceRecords()
            .withProcessInstanceKey(processInstanceKey)
            .limitToProcessInstanceCompleted()
            .toList();

    final long bodyCompletingPosition =
        records.stream()
            .filter(r -> r.getValue().getBpmnElementType() == BpmnElementType.MULTI_INSTANCE_BODY)
            .filter(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETING)
            .findFirst()
            .orElseThrow()
            .getPosition();
    assertThat(records)
        .filteredOn(r -> r.getValue().getBpmnElementType() == BpmnElementType.MANUAL_TASK)
        .filteredOn(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .describedAs("no iteration is activated after the body started completing")
        .allMatch(r -> r.getPosition() < bodyCompletingPosition);
    assertEveryActivatedInstanceHasFinished(records, BpmnElementType.MANUAL_TASK);
    assertThat(
            keysOf(
                records,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_COMPLETED))
        .hasSize(1);
  }

  @Test
  public void shouldNotFailWhenIterationCompletesWhileBodyIsTerminating() {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .multiInstance(
                                mi ->
                                    mi.zeebeInputCollectionExpression("[1, 2]")
                                        .zeebeInputElement("item")
                                        .parallel()
                                        .completionCondition("= numberOfCompletedInstances >= 1")))
                .endEvent()
                .done())
        .deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final var taskJobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(jobType)
            .limit(2)
            .toList();
    final var job = taskJobs.get(0);

    // when
    // The job completion is processed after the cancellation but before the body's termination
    // command, so its COMPLETE_ELEMENT command reaches the iteration after the body is
    // terminating.
    ENGINE.writeRecords(
        RecordToWrite.command()
            .key(processInstanceKey)
            .processInstance(
                ProcessInstanceIntent.CANCEL,
                Records.processInstance(processInstanceKey, processId)
                    .setBpmnElementType(BpmnElementType.PROCESS)),
        RecordToWrite.command().key(job.getKey()).job(JobIntent.COMPLETE, job.getValue()));

    // then
    final var records =
        RecordingExporter.processInstanceRecords()
            .withProcessInstanceKey(processInstanceKey)
            .limitToProcessInstanceTerminated()
            .toList();
    assertThat(records)
        .filteredOn(r -> r.getValue().getBpmnElementType() == BpmnElementType.MULTI_INSTANCE_BODY)
        .extracting(Record::getIntent)
        .contains(ProcessInstanceIntent.ELEMENT_TERMINATED);
    assertThat(
            RecordingExporter.jobRecords(JobIntent.COMPLETED)
                .withProcessInstanceKey(processInstanceKey)
                .withType(jobType)
                .limit(1)
                .map(Record::getKey)
                .collect(Collectors.toList()))
        .describedAs("the job completion was accepted while the body was terminating")
        .containsExactly(job.getKey());
    final List<Record<?>> rejectedIterationCompletions =
        RecordingExporter.expectNoMatchingRecords(
            stream ->
                stream
                    .onlyCommandRejections()
                    .filter(r -> r.getValueType() == ValueType.PROCESS_INSTANCE)
                    .filter(r -> r.getIntent() == ProcessInstanceIntent.COMPLETE_ELEMENT)
                    .filter(
                        r ->
                            ((ProcessInstanceRecordValue) r.getValue()).getBpmnElementType()
                                == BpmnElementType.SERVICE_TASK)
                    .collect(Collectors.toList()));
    assertThat(rejectedIterationCompletions)
        .describedAs("the iteration does not reject a COMPLETE_ELEMENT command")
        .isEmpty();
    final List<Record<?>> errors =
        RecordingExporter.expectNoMatchingRecords(
            stream ->
                stream
                    .filter(r -> r.getValueType() == ValueType.ERROR)
                    .collect(Collectors.toList()));
    assertThat(errors).describedAs("the instance is not banned").isEmpty();
  }

  @Test
  public void shouldCompleteBodyWhenIterationEndListenerCompletesAfterCompletionConditionIsMet() {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    final var endListenerType = jobType + "-end-el";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .zeebeEndExecutionListener(endListenerType)
                            .multiInstance(
                                mi ->
                                    mi.zeebeInputCollectionExpression("[1, 2]")
                                        .zeebeInputElement("item")
                                        .parallel()
                                        .completionCondition("= numberOfCompletedInstances >= 1")))
                .endEvent()
                .done())
        .deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // both iterations wait in ELEMENT_COMPLETING for their end listener job
    final var taskJobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(jobType)
            .limit(2)
            .toList();
    taskJobs.forEach(job -> ENGINE.job().withKey(job.getKey()).complete());
    final var listenerJobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(endListenerType)
            .limit(2)
            .toList();

    // when
    // Written back to back with maxCommandsInBatch(1): the first listener completion meets the
    // completion condition and the body is completing before the second one is processed.
    ENGINE.writeRecords(
        RecordToWrite.command()
            .key(listenerJobs.get(0).getKey())
            .job(JobIntent.COMPLETE, listenerJobs.get(0).getValue()),
        RecordToWrite.command()
            .key(listenerJobs.get(1).getKey())
            .job(JobIntent.COMPLETE, listenerJobs.get(1).getValue()));

    // then
    final var records =
        RecordingExporter.processInstanceRecords()
            .withProcessInstanceKey(processInstanceKey)
            .limitToProcessInstanceCompleted()
            .toList();
    assertThat(
            keysOf(
                records,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_COMPLETING))
        .hasSize(1);
    assertThat(
            keysOf(
                records,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_COMPLETED))
        .hasSize(1);
    assertEveryActivatedInstanceHasFinished(records, BpmnElementType.SERVICE_TASK);
    final List<Record<?>> rejectedBodyCompletions =
        RecordingExporter.expectNoMatchingRecords(
            stream ->
                stream
                    .onlyCommandRejections()
                    .filter(r -> r.getValueType() == ValueType.PROCESS_INSTANCE)
                    .filter(r -> r.getIntent() == ProcessInstanceIntent.COMPLETE_ELEMENT)
                    .filter(
                        r ->
                            ((ProcessInstanceRecordValue) r.getValue()).getBpmnElementType()
                                == BpmnElementType.MULTI_INSTANCE_BODY)
                    .collect(Collectors.toList()));
    assertThat(rejectedBodyCompletions)
        .describedAs("the body does not reject a COMPLETE_ELEMENT command")
        .isEmpty();
    final List<Record<?>> errors =
        RecordingExporter.expectNoMatchingRecords(
            stream ->
                stream
                    .filter(r -> r.getValueType() == ValueType.ERROR)
                    .collect(Collectors.toList()));
    assertThat(errors).describedAs("the instance is not banned").isEmpty();
  }

  @Test
  public void shouldTerminateParallelBodyWhenLastIterationEndListenerCompletesWhileTerminating() {
    assertLastIterationEndListenerCompletesWhileBodyIsTerminating(true);
  }

  @Test
  public void shouldTerminateSequentialBodyWhenLastIterationEndListenerCompletesWhileTerminating() {
    assertLastIterationEndListenerCompletesWhileBodyIsTerminating(false);
  }

  /**
   * An interrupting timer boundary event terminates the body while its only iteration waits for its
   * end listener job. The iteration is not terminated, so when the listener job completes it is the
   * last child to finish and must end the body, otherwise nothing does.
   */
  private void assertLastIterationEndListenerCompletesWhileBodyIsTerminating(
      final boolean parallel) {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    final var endListenerType = jobType + "-end-el";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .zeebeEndExecutionListener(endListenerType)
                            .multiInstance(
                                mi -> {
                                  mi.zeebeInputCollectionExpression("[1]")
                                      .zeebeInputElement("item");
                                  if (parallel) {
                                    mi.parallel();
                                  } else {
                                    mi.sequential();
                                  }
                                }))
                .boundaryEvent("timer", b -> b.cancelActivity(true).timerWithDuration("PT1H"))
                .endEvent("timer-end")
                .moveToActivity("task")
                .endEvent("task-end")
                .done())
        .deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final var taskJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(jobType)
            .getFirst();
    ENGINE.job().withKey(taskJob.getKey()).complete();
    final var listenerJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(endListenerType)
            .getFirst();
    final var timer =
        RecordingExporter.timerRecords(TimerIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when
    // The listener job completion is processed after the timer trigger but before the iteration's
    // termination command, so the iteration finishes while the body is terminating.
    ENGINE.writeRecords(
        RecordToWrite.command().timer(TimerIntent.TRIGGER, timer.getValue()).key(timer.getKey()),
        RecordToWrite.command()
            .key(listenerJob.getKey())
            .job(JobIntent.COMPLETE, listenerJob.getValue()));

    // then
    final var records =
        RecordingExporter.processInstanceRecords()
            .withProcessInstanceKey(processInstanceKey)
            .limitToProcessInstanceCompleted()
            .toList();
    assertThat(
            keysOf(
                records,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_TERMINATED))
        .hasSize(1);
    assertEveryActivatedInstanceHasFinished(records, BpmnElementType.SERVICE_TASK);
    assertThat(records)
        .filteredOn(r -> r.getValue().getElementId().equals("timer-end"))
        .extracting(Record::getIntent)
        .contains(ProcessInstanceIntent.ELEMENT_COMPLETED);
    final List<Record<?>> errors =
        RecordingExporter.expectNoMatchingRecords(
            stream ->
                stream
                    .filter(r -> r.getValueType() == ValueType.ERROR)
                    .collect(Collectors.toList()));
    assertThat(errors).describedAs("the instance is not banned").isEmpty();
  }

  @Test
  public void shouldCompleteProcessInstanceWhenTerminateEndEventIsProcessedBeforeIteration() {
    assertTerminateEndEventNextToParallelMultiInstance(true, false);
  }

  @Test
  public void shouldCompleteProcessInstanceWhenTerminateEndEventIsProcessedAfterIteration() {
    assertTerminateEndEventNextToParallelMultiInstance(false, false);
  }

  @Test
  public void shouldCompleteSubProcessWhenTerminateEndEventIsProcessedBeforeIteration() {
    assertTerminateEndEventNextToParallelMultiInstance(true, true);
  }

  @Test
  public void shouldCompleteSubProcessWhenTerminateEndEventIsProcessedAfterIteration() {
    assertTerminateEndEventNextToParallelMultiInstance(false, true);
  }

  /**
   * A parallel multi-instance body whose completion condition is met, next to a branch that ends in
   * a terminate end event. The body must not complete inside the terminating scope, otherwise its
   * next step is rejected and nothing ends the scope.
   */
  private void assertTerminateEndEventNextToParallelMultiInstance(
      final boolean gateJobFirst, final boolean inSubProcess) {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    final var gateJobType = jobType + "-gate";
    final var start = Bpmn.createExecutableProcess(processId).startEvent();
    final var branches =
        inSubProcess
            ? withBranches(
                    start.subProcess("sub").embeddedSubProcess().startEvent(), jobType, gateJobType)
                .subProcessDone()
                .endEvent()
            : withBranches(start, jobType, gateJobType);
    ENGINE.deployment().withXmlResource(branches.done()).deploy();

    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", List.of(1, 2, 3))
            .create();
    final var iterationJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(jobType)
            .getFirst();
    final var gateJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(gateJobType)
            .getFirst();
    final var iterationCompletion =
        RecordToWrite.command()
            .key(iterationJob.getKey())
            .job(JobIntent.COMPLETE, iterationJob.getValue());
    final var gateCompletion =
        RecordToWrite.command().key(gateJob.getKey()).job(JobIntent.COMPLETE, gateJob.getValue());

    // when
    // Written back to back with maxCommandsInBatch(1), so the two branches interleave.
    if (gateJobFirst) {
      ENGINE.writeRecords(gateCompletion, iterationCompletion);
    } else {
      ENGINE.writeRecords(iterationCompletion, gateCompletion);
    }

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementType(BpmnElementType.PROCESS))
        .extracting(Record::getIntent)
        .contains(ELEMENT_COMPLETED);
  }

  private static EndEventBuilder withBranches(
      final AbstractFlowNodeBuilder<?, ?> start, final String jobType, final String gateJobType) {
    return start
        .parallelGateway("fork")
        .serviceTask(
            "mi",
            t ->
                t.zeebeJobType(jobType)
                    .multiInstance(
                        mi ->
                            mi.zeebeInputCollectionExpression("=items")
                                .zeebeInputElement("item")
                                .parallel()
                                .completionCondition("= numberOfCompletedInstances >= 1")))
        .parallelGateway("join")
        .endEvent()
        .moveToNode("fork")
        .serviceTask("gate", t -> t.zeebeJobType(gateJobType))
        .endEvent("terminate")
        .terminate();
  }

  private static void assertEveryActivatedInstanceHasFinished(
      final List<Record<ProcessInstanceRecordValue>> records, final BpmnElementType elementType) {
    final var finished = new HashSet<>(keysOf(records, elementType, ELEMENT_COMPLETED));
    finished.addAll(keysOf(records, elementType, ELEMENT_TERMINATED));
    assertThat(keysOf(records, elementType, ELEMENT_ACTIVATED)).isNotEmpty().isSubsetOf(finished);
  }

  private static Set<Long> keysOf(
      final List<Record<ProcessInstanceRecordValue>> records,
      final BpmnElementType elementType,
      final ProcessInstanceIntent intent) {
    return records.stream()
        .filter(r -> r.getValue().getBpmnElementType() == elementType)
        .filter(r -> r.getIntent() == intent)
        .map(Record::getKey)
        .collect(Collectors.toSet());
  }
}
