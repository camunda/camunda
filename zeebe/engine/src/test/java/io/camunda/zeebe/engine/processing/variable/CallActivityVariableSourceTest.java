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
import io.camunda.zeebe.model.bpmn.builder.CallActivityBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.function.Consumer;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that a call activity copies between the calling and the called
 * process instance. The source names the operation, and the call activity as the causing element.
 */
public final class CallActivityVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String childProcessId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceLocalCopyOfCallActivityWithoutPropagationFromCallActivityOutput() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .callActivity(
                    "call",
                    c -> c.zeebeProcessId(childProcessId).zeebePropagateAllChildVariables(false))
                .endEvent()
                .done())
        .withXmlResource(
            Bpmn.createExecutableProcess(childProcessId)
                .startEvent()
                .serviceTask("childTask", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long callKey = elementInstanceKey(processInstanceKey, "call");
    final var childJob =
        RecordingExporter.jobRecords(JobIntent.CREATED).withType(jobType).getFirst();

    // when
    ENGINE.job().withKey(childJob.getKey()).withVariable("z", 1).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "z"))
        .filteredOn(record -> record.getValue().getScopeKey() == callKey)
        .extracting(CallActivityVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.CALL_ACTIVITY_OUTPUT, callKey, "call"));
  }

  @Test
  public void shouldSourcePropagatedVariableOfCallActivityFromCallActivityOutput() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .callActivity("call", c -> c.zeebeProcessId(childProcessId))
                .endEvent()
                .done())
        .withXmlResource(
            Bpmn.createExecutableProcess(childProcessId)
                .startEvent()
                .serviceTask("childTask", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long callKey = elementInstanceKey(processInstanceKey, "call");
    final var childJob =
        RecordingExporter.jobRecords(JobIntent.CREATED).withType(jobType).getFirst();

    // when
    ENGINE.job().withKey(childJob.getKey()).withVariable("z", 1).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "z"))
        .filteredOn(record -> record.getValue().getScopeKey() == processInstanceKey)
        .extracting(CallActivityVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.CALL_ACTIVITY_OUTPUT, callKey, "call"));
  }

  @Test
  public void shouldSourceCopyOfParentVariablesFromCallActivityInput() {
    // given
    deployCallActivity(c -> {});

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("x", 1).create();

    // then
    final long callKey = elementInstanceKey(processInstanceKey, "call");
    final long childKey = childInstanceKey(processInstanceKey);
    final var copy = createdVariable(childKey, "x");
    assertThat(copy.getValue().getScopeKey()).isEqualTo(childKey);
    assertThat(sourceOf(copy))
        .isEqualTo(tuple(VariableOperationType.CALL_ACTIVITY_INPUT, callKey, "call"));
  }

  @Test
  public void shouldSourceCopyOfInputMappingResultFromCallActivityInput() {
    // given
    deployCallActivity(
        c -> c.zeebePropagateAllParentVariables(false).zeebeInputExpression("x", "y"));

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("x", 1).create();

    // then
    final long callKey = elementInstanceKey(processInstanceKey, "call");
    final long childKey = childInstanceKey(processInstanceKey);
    final var copy = createdVariable(childKey, "y");
    assertThat(copy.getValue().getScopeKey()).isEqualTo(childKey);
    assertThat(sourceOf(copy))
        .isEqualTo(tuple(VariableOperationType.CALL_ACTIVITY_INPUT, callKey, "call"));
  }

  @Test
  public void shouldKeepSourceOfEachStepOnRoundTripThroughCallActivity() {
    // given
    deployCallActivity(c -> {});
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("x", 1).create();
    final long callKey = elementInstanceKey(processInstanceKey, "call");
    final long childKey = childInstanceKey(processInstanceKey);
    final long childTaskKey = elementInstanceKey(childKey, "childTask");

    // when
    ENGINE.job().ofInstance(childKey).withType(jobType).withVariable("x", 2).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(
            Record::getIntent,
            record -> record.getValue().getScopeKey(),
            CallActivityVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED,
                childKey,
                tuple(VariableOperationType.CALL_ACTIVITY_INPUT, callKey, "call")),
            tuple(
                VariableIntent.UPDATED,
                childKey,
                tuple(VariableOperationType.JOB_COMPLETION, childTaskKey, "childTask")),
            tuple(
                VariableIntent.UPDATED,
                processInstanceKey,
                tuple(VariableOperationType.CALL_ACTIVITY_OUTPUT, callKey, "call")));
  }

  @Test
  public void shouldSourceCopiesOfMultiInstanceCallActivityFromInnerInstance() {
    // given
    deployCallActivity(c -> c.multiInstance(m -> m.zeebeInputCollectionExpression("[1]")));

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long bodyKey = elementInstanceKey(processInstanceKey, "call");
    final long innerKey =
        elementInstanceKey(processInstanceKey, "call", BpmnElementType.CALL_ACTIVITY);
    final long childKey = childInstanceKey(processInstanceKey);
    ENGINE.job().ofInstance(childKey).withType(jobType).withVariable("z", 1).complete();

    // then
    assertThat(innerKey).isNotEqualTo(bodyKey);
    assertThat(sourceOf(createdVariable(childKey, "loopCounter")))
        .isEqualTo(tuple(VariableOperationType.CALL_ACTIVITY_INPUT, innerKey, "call"));
    assertThat(variableRecords(processInstanceKey, "z"))
        .filteredOn(record -> record.getValue().getProcessInstanceKey() == processInstanceKey)
        .extracting(CallActivityVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.CALL_ACTIVITY_OUTPUT, innerKey, "call"));
  }

  /** Deploys a parent with the call activity "call" and a child that waits on a job. */
  private void deployCallActivity(final Consumer<CallActivityBuilder> callActivity) {
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .callActivity(
                    "call",
                    c -> {
                      c.zeebeProcessId(childProcessId);
                      callActivity.accept(c);
                    })
                .endEvent()
                .done())
        .withXmlResource(
            Bpmn.createExecutableProcess(childProcessId)
                .startEvent()
                .serviceTask("childTask", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done())
        .deploy();
  }

  private static long childInstanceKey(final long parentProcessInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withParentProcessInstanceKey(parentProcessInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst()
        .getKey();
  }

  private static Record<VariableRecordValue> createdVariable(
      final long processInstanceKey, final String name) {
    return RecordingExporter.variableRecords(VariableIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withName(name)
        .getFirst();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  private static long elementInstanceKey(
      final long processInstanceKey, final String elementId, final BpmnElementType elementType) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .withElementType(elementType)
        .getFirst()
        .getKey();
  }

  /** Returns the variable records until the process instance is completed. */
  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .toList()
        .stream()
        .filter(record -> record.getValue().getName().equals(name))
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
