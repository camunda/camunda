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
 * and the script task that evaluated the expression.
 */
public final class ScriptResultVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceCreatedResultVariableFromScriptTask() {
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
        .extracting(ScriptResultVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.UNKNOWN, taskKey, "task"));
  }

  @Test
  public void shouldSourceResultVariableOfScriptTaskWithTaskHeaderFromScriptTask() {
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
        .containsExactly(tuple(VariableOperationType.UNKNOWN, taskKey, "task"));
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .filter(record -> record.getValue().getName().equals(name))
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
