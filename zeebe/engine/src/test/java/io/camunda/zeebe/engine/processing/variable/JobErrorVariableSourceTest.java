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
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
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
 * Checks the source of the variables that a job writes when it throws an error. The causing element
 * is the error catch event, because the catch event writes the variables when it catches the error.
 */
public final class JobErrorVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String childProcessId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();
  private final String errorCode = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceVariableOfErrorBoundaryEventFromJobError() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .boundaryEvent("error", b -> b.error(errorCode))
                .endEvent()
                .done());

    // when
    throwErrorWithVariable(processInstanceKey);

    // then
    final long boundaryKey = elementInstanceKey(processInstanceKey, "error");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(record -> record.getValue().getScopeKey(), JobErrorVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(boundaryKey, tuple(VariableOperationType.JOB_ERROR, boundaryKey, "error")));
  }

  @Test
  public void shouldSourceVariableOfErrorEventSubProcessFromJobError() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .eventSubProcess(
                    "handler",
                    s -> s.startEvent("error-start").error(errorCode).interrupting(true).endEvent())
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());

    // when
    throwErrorWithVariable(processInstanceKey);

    // then
    final long startEventKey = elementInstanceKey(processInstanceKey, "error-start");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(record -> record.getValue().getScopeKey(), JobErrorVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey,
                tuple(VariableOperationType.JOB_ERROR, startEventKey, "error-start")));
  }

  @Test
  public void shouldSourceVariableOfCallActivityBoundaryEventFromJobError() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(childProcessId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .callActivity("call", c -> c.zeebeProcessId(childProcessId))
                .boundaryEvent("error", b -> b.error(errorCode))
                .endEvent()
                .done());
    final long childInstanceKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withType(jobType)
            .getFirst()
            .getValue()
            .getProcessInstanceKey();

    // when
    throwErrorWithVariable(childInstanceKey);

    // then
    final long boundaryKey = elementInstanceKey(processInstanceKey, "error");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(record -> record.getValue().getScopeKey(), JobErrorVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(boundaryKey, tuple(VariableOperationType.JOB_ERROR, boundaryKey, "error")));
  }

  @Test
  public void shouldSourceMappedVariableOfErrorBoundaryEventFromOutputMapping() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .boundaryEvent(
                    "error", b -> b.error(errorCode).zeebeOutputExpression("x", "mapped"))
                .endEvent()
                .done());

    // when
    throwErrorWithVariable(processInstanceKey);

    // then
    final long boundaryKey = elementInstanceKey(processInstanceKey, "error");
    assertThat(variableRecords(processInstanceKey))
        .extracting(record -> record.getValue().getName(), JobErrorVariableSourceTest::sourceOf)
        .containsExactly(
            tuple("x", tuple(VariableOperationType.JOB_ERROR, boundaryKey, "error")),
            tuple("mapped", tuple(VariableOperationType.OUTPUT_MAPPING, boundaryKey, "error")));
  }

  @Test
  public void shouldSourceVariableOfAdHocSubProcessJobErrorFromJobError() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess("ahsp", ahsp -> ahsp.task("inner"))
                .zeebeJobType(jobType)
                .boundaryEvent("error", b -> b.error(errorCode))
                .endEvent()
                .done());

    // when
    throwErrorWithVariable(processInstanceKey);

    // then
    final long boundaryKey = elementInstanceKey(processInstanceKey, "error");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(record -> record.getValue().getScopeKey(), JobErrorVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(boundaryKey, tuple(VariableOperationType.JOB_ERROR, boundaryKey, "error")));
  }

  @Test
  public void shouldSourceMappedVariableOfErrorEventSubProcessFromOutputMapping() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .eventSubProcess(
                    "handler",
                    s ->
                        s.startEvent("error-start")
                            .error(errorCode)
                            .zeebeOutputExpression("x", "mapped")
                            .interrupting(true)
                            .endEvent())
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());

    // when
    throwErrorWithVariable(processInstanceKey);

    // then
    final long startEventKey = elementInstanceKey(processInstanceKey, "error-start");
    assertThat(variableRecords(processInstanceKey))
        .extracting(
            record -> record.getValue().getName(),
            record -> record.getValue().getScopeKey(),
            JobErrorVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                "x",
                startEventKey,
                tuple(VariableOperationType.JOB_ERROR, startEventKey, "error-start")),
            tuple(
                "mapped",
                processInstanceKey,
                tuple(VariableOperationType.OUTPUT_MAPPING, startEventKey, "error-start")));
  }

  private void throwErrorWithVariable(final long processInstanceKey) {
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(jobType)
        .withErrorCode(errorCode)
        .withVariable("x", 1)
        .throwError();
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

  /** Returns the variable records until the process instance is completed. */
  private static List<Record<VariableRecordValue>> variableRecords(final long processInstanceKey) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .toList();
  }

  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name) {
    return variableRecords(processInstanceKey).stream()
        .filter(record -> record.getValue().getName().equals(name))
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
