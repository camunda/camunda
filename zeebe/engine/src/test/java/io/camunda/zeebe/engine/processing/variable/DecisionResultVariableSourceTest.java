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
import io.camunda.zeebe.model.bpmn.builder.BusinessRuleTaskBuilder;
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
import java.util.function.UnaryOperator;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the result variable of a business rule task with a called decision. The
 * source names the operation, and the business rule task that evaluated the decision. A business
 * rule task with a job type is a job worker task, and its variables are checked in {@link
 * EventPayloadVariableSourceTest}.
 */
public final class DecisionResultVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceCreatedResultVariableFromDecisionResult() {
    // given
    deployProcess(t -> t);

    // when
    final long processInstanceKey = createInstanceWithLightsaberColor();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(Record::getIntent, DecisionResultVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED,
                tuple(VariableOperationType.DECISION_RESULT, taskKey, "task")));
  }

  @Test
  public void shouldSourceUpdatedResultVariableFromDecisionResult() {
    // given
    deployProcess(t -> t);

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("lightsaberColor", "blue")
            .withVariable("result", "none")
            .create();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .filteredOn(record -> record.getIntent() == VariableIntent.UPDATED)
        .extracting(DecisionResultVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.DECISION_RESULT, taskKey, "task"));
  }

  @Test
  public void shouldSourceLocalCopyFromDecisionResultWithOutputMapping() {
    // given
    deployProcess(t -> t.zeebeOutputExpression("result", "total"));

    // when
    final long processInstanceKey = createInstanceWithLightsaberColor();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(
            record -> record.getValue().getScopeKey(), DecisionResultVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(taskKey, tuple(VariableOperationType.DECISION_RESULT, taskKey, "task")));
    assertThat(variableRecords(processInstanceKey, "total"))
        .extracting(
            record -> record.getValue().getScopeKey(), DecisionResultVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey, tuple(VariableOperationType.OUTPUT_MAPPING, taskKey, "task")));
  }

  @Test
  public void shouldSourceResultVariableOfBusinessRuleTaskWithTaskHeaderFromDecisionResult() {
    // given
    deployProcess(t -> t.zeebeTaskHeader("key", "value"));

    // when
    final long processInstanceKey = createInstanceWithLightsaberColor();

    // then
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(DecisionResultVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.DECISION_RESULT, taskKey, "task"));
  }

  @Test
  public void shouldSourceEachResultOfMultiInstanceBusinessRuleTaskFromItsOwnInstance() {
    // given
    deployProcess(
        t ->
            t.multiInstance(
                m ->
                    m.sequential()
                        .zeebeInputCollectionExpression("[\"blue\",\"red\"]")
                        .zeebeInputElement("lightsaberColor")));

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final var innerInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.BUSINESS_RULE_TASK)
            .limit(2)
            .map(Record::getKey)
            .toList();
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(
            record -> record.getValue().getValue(), DecisionResultVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                "\"Jedi\"",
                tuple(VariableOperationType.DECISION_RESULT, innerInstanceKeys.get(0), "task")),
            tuple(
                "\"Sith\"",
                tuple(VariableOperationType.DECISION_RESULT, innerInstanceKeys.get(1), "task")));
  }

  /** Deploys the decision and a process with the business rule task "task" that calls it. */
  private void deployProcess(final UnaryOperator<BusinessRuleTaskBuilder> taskConfig) {
    ENGINE
        .deployment()
        .withXmlClasspathResource("/dmn/drg-force-user.dmn")
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .businessRuleTask(
                    "task",
                    t ->
                        taskConfig
                            .apply(t.zeebeCalledDecisionId("jedi_or_sith"))
                            .zeebeResultVariable("result"))
                .endEvent()
                .done())
        .deploy();
  }

  private long createInstanceWithLightsaberColor() {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable("lightsaberColor", "blue")
        .create();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  /** Returns the variable records until the process instance is completed. */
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
