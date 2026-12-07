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
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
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
 * Checks the source of the result variable of a FEEL script task. The source names the operation,
 * and the script task that evaluated the expression. A script task with a job type is a job worker
 * task, and its variables are checked in {@link EventPayloadVariableSourceTest}.
 */
public final class ScriptResultVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String listenerType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceCreatedResultVariableFromScriptResult() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask("task", t -> t.zeebeExpression("= 1 + 1").zeebeResultVariable("result"))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(Record::getIntent, ScriptResultVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED,
                tuple(VariableOperationType.SCRIPT_RESULT, taskKey, "task")));
  }

  @Test
  public void shouldSourceUpdatedResultVariableFromScriptResult() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask("task", t -> t.zeebeExpression("= 1 + 1").zeebeResultVariable("result"))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("result", 0).create();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .filteredOn(record -> record.getIntent() == VariableIntent.UPDATED)
        .extracting(ScriptResultVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.SCRIPT_RESULT, taskKey, "task"));
  }

  @Test
  public void shouldSourceLocalCopyFromScriptResultWithOutputMapping() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask(
                    "task",
                    t ->
                        t.zeebeExpression("= 1 + 1")
                            .zeebeResultVariable("result")
                            .zeebeOutputExpression("result", "total"))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey))
        .extracting(
            record -> record.getValue().getName(),
            record -> record.getValue().getScopeKey(),
            ScriptResultVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(
            tuple("result", taskKey, tuple(VariableOperationType.SCRIPT_RESULT, taskKey, "task")),
            tuple(
                "total",
                processInstanceKey,
                tuple(VariableOperationType.OUTPUT_MAPPING, taskKey, "task")));
  }

  @Test
  public void shouldSourceResultVariableOfScriptTaskWithTaskHeaderFromScriptResult() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask(
                    "task",
                    t ->
                        t.zeebeExpression("= 1 + 1")
                            .zeebeResultVariable("result")
                            .zeebeTaskHeader("key", "value"))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(ScriptResultVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.SCRIPT_RESULT, taskKey, "task"));
  }

  @Test
  public void shouldKeepListenerSourceOfStartListenerVariableOnScriptTask() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask(
                    "task",
                    t ->
                        t.zeebeExpression("= 1 + 1")
                            .zeebeResultVariable("result")
                            .zeebeStartExecutionListener(listenerType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(listenerType)
        .withVariable("x", 1)
        .complete();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey))
        .extracting(record -> record.getValue().getName(), ScriptResultVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(
            tuple("x", tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, taskKey, "task")),
            tuple("result", tuple(VariableOperationType.SCRIPT_RESULT, taskKey, "task")));
  }

  @Test
  public void shouldKeepListenerSourceOfEndListenerVariableOnScriptTask() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask(
                    "task",
                    t ->
                        t.zeebeExpression("= 1 + 1")
                            .zeebeResultVariable("result")
                            .zeebeEndExecutionListener(listenerType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(listenerType)
        .withVariable("x", 1)
        .complete();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey))
        .extracting(record -> record.getValue().getName(), ScriptResultVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(
            tuple("x", tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, taskKey, "task")),
            tuple("result", tuple(VariableOperationType.SCRIPT_RESULT, taskKey, "task")));
  }

  @Test
  public void shouldSourceEachResultOfMultiInstanceScriptTaskFromItsOwnInstance() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .scriptTask(
                    "task",
                    t ->
                        t.zeebeExpression("= item * 10")
                            .zeebeResultVariable("result")
                            .multiInstance(
                                m ->
                                    m.sequential()
                                        .zeebeInputCollectionExpression("[1,2]")
                                        .zeebeInputElement("item")))
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final var innerInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SCRIPT_TASK)
            .limit(2)
            .map(Record::getKey)
            .toList();
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(
            record -> record.getValue().getValue(), ScriptResultVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                "10", tuple(VariableOperationType.SCRIPT_RESULT, innerInstanceKeys.get(0), "task")),
            tuple(
                "20",
                tuple(VariableOperationType.SCRIPT_RESULT, innerInstanceKeys.get(1), "task")));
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
