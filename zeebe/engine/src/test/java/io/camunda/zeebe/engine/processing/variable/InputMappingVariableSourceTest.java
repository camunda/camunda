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
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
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
 * Checks the source of the variables that an input mapping writes. The source names the operation,
 * and the element whose input mapping wrote the variable. The variables that the mapping reads keep
 * their own source.
 */
public final class InputMappingVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceMappedVariableFromInputMappingAndKeepSourceOfReadVariable() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "notify", t -> t.zeebeJobType(jobType).zeebeInputExpression("approved", "flag"))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("approved", true).create();
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // then
    final long notifyKey = elementInstanceKey(processInstanceKey, "notify");
    assertThat(variableRecordsFromCreation(processInstanceKey))
        .extracting(
            record -> record.getValue().getName(),
            record -> record.getValue().getScopeKey(),
            InputMappingVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(
            tuple(
                "approved",
                processInstanceKey,
                tuple(VariableOperationType.PROCESS_INSTANCE_CREATION, -1L, "")),
            tuple(
                "flag",
                notifyKey,
                tuple(VariableOperationType.INPUT_MAPPING, notifyKey, "notify")));
  }

  @Test
  public void shouldSourceMappedVariableOfMultiInstanceFromInnerInstance() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .zeebeInputExpression("item", "local")
                            .multiInstance(
                                m ->
                                    m.sequential()
                                        .zeebeInputCollectionExpression("[1,2]")
                                        .zeebeInputElement("item")))
                .endEvent()
                .done());

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();
    final var secondJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(jobType)
            .skip(1)
            .getFirst();
    ENGINE.job().withKey(secondJob.getKey()).complete();

    // then
    final var innerInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .limit(2)
            .map(Record::getKey)
            .toList();
    assertThat(variableRecords(processInstanceKey, "local"))
        .extracting(
            record -> record.getValue().getValue(), InputMappingVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                "1", tuple(VariableOperationType.INPUT_MAPPING, innerInstanceKeys.get(0), "task")),
            tuple(
                "2", tuple(VariableOperationType.INPUT_MAPPING, innerInstanceKeys.get(1), "task")));
    assertThat(variableRecordsExcept(processInstanceKey, "local"))
        .isNotEmpty()
        .extracting(record -> record.getValue().getSource().getType())
        .doesNotContain(VariableOperationType.INPUT_MAPPING);
  }

  @Test
  public void shouldSourceMappedVariableOfAdHocSubProcessFromAdHocSubProcess() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess(
                    "ahsp",
                    a -> {
                      a.zeebeActiveElementsCollectionExpression("activateElements")
                          .zeebeOutputCollection("results")
                          .zeebeOutputElementExpression("result")
                          .zeebeInputExpression("=1", "local");
                      a.serviceTask("task", t -> t.zeebeJobType(jobType));
                    })
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("activateElements", List.of("task"))
            .create();
    final long ahspKey = elementInstanceKey(processInstanceKey, "ahsp");

    // when
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(jobType)
        .withVariable("result", 1)
        .complete();

    // then
    assertThat(variableRecords(processInstanceKey, "local"))
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.INPUT_MAPPING, ahspKey, "ahsp"));
    assertThat(variableRecordsExcept(processInstanceKey, "local"))
        .isNotEmpty()
        .extracting(record -> record.getValue().getSource().getType())
        .doesNotContain(VariableOperationType.INPUT_MAPPING);
  }

  @Test
  public void shouldSourceMappedVariableOfActivityInAdHocSubProcessFromActivity() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess(
                    "ahsp",
                    a -> {
                      a.zeebeActiveElementsCollectionExpression("activateElements");
                      a.serviceTask(
                          "task", t -> t.zeebeJobType(jobType).zeebeInputExpression("=2", "local"));
                    })
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("activateElements", List.of("task"))
            .create();
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "local"))
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.INPUT_MAPPING, taskKey, "task"));
  }

  @Test
  public void shouldSourceMappedVariableOfCallActivityAndNotItsChildCopy() {
    // given
    final var childProcessId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .callActivity(
                    "call",
                    c ->
                        c.zeebeProcessId(childProcessId)
                            .zeebePropagateAllParentVariables(false)
                            .zeebeInputExpression("=1", "local"))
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
    ENGINE.job().withKey(childJob.getKey()).complete();

    // then
    final var localRecords = variableRecords(processInstanceKey, "local");
    assertThat(localRecords)
        .filteredOn(record -> record.getValue().getScopeKey() == callKey)
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.INPUT_MAPPING, callKey, "call"));
    assertThat(localRecords)
        .filteredOn(record -> record.getValue().getProcessInstanceKey() != processInstanceKey)
        .extracting(record -> record.getValue().getSource().getType())
        .hasSize(1)
        .doesNotContain(VariableOperationType.INPUT_MAPPING);
  }

  @Test
  public void shouldSourceMappedVariableOfSubProcessFromSubProcess() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .subProcess(
                    "sub",
                    s ->
                        s.zeebeInputExpression("=1", "local")
                            .embeddedSubProcess()
                            .startEvent()
                            .endEvent())
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final long subKey = elementInstanceKey(processInstanceKey, "sub");
    assertThat(variableRecords(processInstanceKey, "local"))
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.INPUT_MAPPING, subKey, "sub"));
  }

  @Test
  public void shouldSourceMappedVariableOfJobBasedUserTaskFromUserTask() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", t -> t.zeebeInputExpression("=1", "local"))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(Protocol.USER_TASK_JOB_TYPE).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "local"))
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.INPUT_MAPPING, taskKey, "task"));
  }

  @Test
  public void shouldSourceMappedVariableOfSignalThrowEventAndNotItsSignalPayload() {
    // given
    final var signalName = Strings.newRandomValidBpmnId();
    final var catchProcessId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .intermediateThrowEvent(
                    "throw", e -> e.signal(signalName).zeebeInputExpression("=1", "local"))
                .endEvent()
                .done())
        .withXmlResource(
            Bpmn.createExecutableProcess(catchProcessId)
                .startEvent()
                .signal(signalName)
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final long throwKey = elementInstanceKey(processInstanceKey, "throw");
    final var localRecords =
        RecordingExporter.variableRecords().withName("local").limit(2).toList();
    assertThat(localRecords)
        .filteredOn(record -> record.getValue().getScopeKey() == throwKey)
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.INPUT_MAPPING, throwKey, "throw"));
    assertThat(localRecords)
        .filteredOn(record -> record.getValue().getProcessInstanceKey() != processInstanceKey)
        .extracting(record -> record.getValue().getSource().getType())
        .hasSize(1)
        .doesNotContain(VariableOperationType.INPUT_MAPPING);
  }

  /** Native user tasks keep the unknown source until camunda/pdp-3517-variable-trace#107. */
  @Test
  public void shouldNotSourceMappedVariableOfNativeUserTaskFromInputMapping() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", t -> t.zeebeUserTask().zeebeInputExpression("=1", "local"))
                .endEvent()
                .done());

    // when
    ENGINE.userTask().ofInstance(processInstanceKey).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "local"))
        .extracting(InputMappingVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.UNKNOWN, -1L, ""));
  }

  private long createInstance(final BpmnModelInstance process) {
    ENGINE.deployment().withXmlResource(process).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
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

  /**
   * Also returns the variables of the creation, which are written before the instance activates.
   */
  private static List<Record<VariableRecordValue>> variableRecordsFromCreation(
      final long processInstanceKey) {
    return RecordingExporter.records()
        .limitToProcessInstance(processInstanceKey)
        .variableRecords()
        .withProcessInstanceKey(processInstanceKey)
        .toList();
  }

  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name) {
    return variableRecords(processInstanceKey).stream()
        .filter(record -> record.getValue().getName().equals(name))
        .toList();
  }

  private static List<Record<VariableRecordValue>> variableRecordsExcept(
      final long processInstanceKey, final String name) {
    return variableRecords(processInstanceKey).stream()
        .filter(record -> !record.getValue().getName().equals(name))
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
