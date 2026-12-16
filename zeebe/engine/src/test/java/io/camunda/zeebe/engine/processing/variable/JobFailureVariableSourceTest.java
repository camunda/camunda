/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.variable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that a failed job writes. Every kind of job gives {@code
 * JOB_FAILURE}, and the causing element is the element of the job.
 */
public final class JobFailureVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();
  private final String listenerType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceCreatedVariableOfFailedJobFromJobFailure() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    failJobWithVariable(processInstanceKey, jobType, 1);

    // then
    assertThat(variableRecords(processInstanceKey, 1))
        .extracting(Record::getIntent, JobFailureVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED, tuple(VariableOperationType.JOB_FAILURE, taskKey, "task")));
  }

  @Test
  public void shouldSourceUpdatedVariableOfFailedJobFromJobFailure() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    failJobWithVariable(processInstanceKey, jobType, 1);

    // when
    failJobWithVariable(processInstanceKey, jobType, 2);

    // then
    assertThat(variableRecords(processInstanceKey, 2))
        .extracting(Record::getIntent, JobFailureVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED, tuple(VariableOperationType.JOB_FAILURE, taskKey, "task")),
            tuple(
                VariableIntent.UPDATED, tuple(VariableOperationType.JOB_FAILURE, taskKey, "task")));
  }

  @Test
  public void shouldSourceVariableOfFailedExecutionListenerJobFromJobFailure() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task", t -> t.zeebeJobType(jobType).zeebeStartExecutionListener(listenerType))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    failJobWithVariable(processInstanceKey, listenerType, 1);

    // then
    assertThat(variableRecords(processInstanceKey, 1))
        .extracting(JobFailureVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.JOB_FAILURE, taskKey, "task"));
  }

  @Test
  public void shouldSourceVariableOfFailedTaskListenerJobFromJobFailure() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task")
                .zeebeUserTask()
                .zeebeTaskListener(l -> l.creating().type(listenerType))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    failJobWithVariable(processInstanceKey, listenerType, 1);

    // then
    assertThat(variableRecords(processInstanceKey, 1))
        .extracting(JobFailureVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.JOB_FAILURE, taskKey, "task"));
  }

  @Test
  public void shouldSourceVariableOfFailedAdHocSubProcessJobFromJobFailure() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess("ahsp", ahsp -> ahsp.task("inner"))
                .zeebeJobType(jobType)
                .endEvent()
                .done());
    final long adHocSubProcessKey = elementInstanceKey(processInstanceKey, "ahsp");

    // when
    failJobWithVariable(processInstanceKey, jobType, 1);

    // then
    assertThat(variableRecords(processInstanceKey, 1))
        .extracting(JobFailureVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.JOB_FAILURE, adHocSubProcessKey, "ahsp"));
  }

  private void failJobWithVariable(
      final long processInstanceKey, final String type, final int value) {
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(type)
        .withRetries(1)
        .withVariable("x", value)
        .fail();
  }

  private long createInstance(final BpmnModelInstance process) {
    ENGINE.deployment().withXmlResource(process).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  /** Returns the first records of the variable x. The failed job keeps the instance running. */
  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final int count) {
    return RecordingExporter.variableRecords()
        .withProcessInstanceKey(processInstanceKey)
        .withName("x")
        .limit(count)
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
