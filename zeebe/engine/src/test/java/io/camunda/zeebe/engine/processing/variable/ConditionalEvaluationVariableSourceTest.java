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

import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that an evaluate conditional request writes. The source names
 * the operation, and the conditional start event that started the process instance.
 */
public final class ConditionalEvaluationVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceVariableOfConditionalStartEventFromConditionalEvaluation() {
    // given
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent("start")
                .condition(c -> c.condition("=x > 10"))
                .endEvent()
                .done());

    // when
    final long processInstanceKey = evaluate(processDefinitionKey, Map.of("x", 100));

    // then
    final long startKey = elementInstanceKey(processInstanceKey, "start");
    final var source = tuple(VariableOperationType.CONDITIONAL_EVALUATION, startKey, "start");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            ConditionalEvaluationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(startKey, source), tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariablesOfEachMatchedStartEventFromItsStartEvent() {
    // given
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent("start1")
                .condition(c -> c.condition("=x > 10"))
                .endEvent("end1")
                .moveToProcess(processId)
                .startEvent("start2")
                .condition(c -> c.condition("=x > 5"))
                .endEvent("end2")
                .done());

    // when
    final var evaluated =
        ENGINE
            .conditionalEvaluation()
            .withProcessDefinitionKey(processDefinitionKey)
            .withVariables(Map.of("x", 100))
            .evaluate();

    // then
    final var instances = evaluated.getValue().getStartedProcessInstances();
    assertThat(instances).hasSize(2);
    final var startEventIds = new ArrayList<String>();
    for (final var instance : instances) {
      final long processInstanceKey = instance.getProcessInstanceKey();
      final var startEvent = startEvent(processInstanceKey);
      final var source =
          tuple(
              VariableOperationType.CONDITIONAL_EVALUATION,
              startEvent.getKey(),
              startEvent.getValue().getElementId());
      assertThat(variableRecords(processInstanceKey, "x"))
          .extracting(ConditionalEvaluationVariableSourceTest::sourceOf)
          .containsExactly(source, source);
      startEventIds.add(startEvent.getValue().getElementId());
    }
    assertThat(startEventIds).containsExactlyInAnyOrder("start1", "start2");
  }

  @Test
  public void shouldSourceOutputMappingResultOfConditionalStartEventFromOutputMapping() {
    // given
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent("start")
                .condition(c -> c.condition("=x > 10"))
                .zeebeOutputExpression("x * 2", "total")
                .endEvent()
                .done());

    // when
    final long processInstanceKey = evaluate(processDefinitionKey, Map.of("x", 100));

    // then
    final long startKey = elementInstanceKey(processInstanceKey, "start");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            ConditionalEvaluationVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                startKey, tuple(VariableOperationType.CONDITIONAL_EVALUATION, startKey, "start")));
    assertThat(variableRecords(processInstanceKey, "total"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            ConditionalEvaluationVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey,
                tuple(VariableOperationType.OUTPUT_MAPPING, startKey, "start")));
  }

  @Test
  public void shouldKeepRequesterIdentityOnConditionalStartVariables() {
    // given
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent("start")
                .condition(c -> c.condition("=x > 10"))
                .endEvent()
                .done());

    // when
    final var evaluated =
        ENGINE
            .conditionalEvaluation()
            .withProcessDefinitionKey(processDefinitionKey)
            .withVariables(Map.of("x", 100))
            .evaluate("alice");

    // then
    final long processInstanceKey =
        evaluated.getValue().getStartedProcessInstances().getFirst().getProcessInstanceKey();
    final var records = variableRecords(processInstanceKey, "x");
    assertThat(records).hasSize(2);
    assertThat(records)
        .allSatisfy(
            record ->
                assertThat(record.getAuthorizations())
                    .containsEntry(Authorization.AUTHORIZED_USERNAME, "alice"));
  }

  @Test
  public void shouldWriteConditionalStartVariablesUnderListenerWorkerIdentity() {
    // given
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .zeebeStartExecutionListener(jobType)
                .startEvent("start")
                .condition(c -> c.condition("=x > 10"))
                .endEvent()
                .done());
    final long processInstanceKey =
        ENGINE
            .conditionalEvaluation()
            .withProcessDefinitionKey(processDefinitionKey)
            .withVariables(Map.of("x", 100))
            .evaluate("alice")
            .getValue()
            .getStartedProcessInstances()
            .getFirst()
            .getProcessInstanceKey();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete("listener-worker");

    // then
    final long startKey = elementInstanceKey(processInstanceKey, "start");
    final var source = tuple(VariableOperationType.CONDITIONAL_EVALUATION, startKey, "start");
    final var records = variableRecords(processInstanceKey, "x");
    assertThat(records)
        .extracting(
            record -> record.getValue().getScopeKey(),
            ConditionalEvaluationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(startKey, source), tuple(processInstanceKey, source));
    assertThat(records)
        .allSatisfy(
            record ->
                assertThat(record.getAuthorizations())
                    .containsEntry(Authorization.AUTHORIZED_USERNAME, "listener-worker"));
  }

  @Test
  public void shouldNotUseConditionalEvaluationForVariableChangeTriggeredEventSubProcess() {
    // given
    deploy(
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", t -> t.zeebeJobType(jobType))
            .endEvent()
            .moveToProcess(processId)
            .eventSubProcess()
            .startEvent("start")
            .condition(c -> c.condition("=y > 5"))
            .endEvent()
            .subProcessDone()
            .done());
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Map.of("y", 10)).update();

    // then
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId("start")
        .await();
    assertThat(variableRecords(processInstanceKey, "y"))
        .extracting(record -> record.getValue().getSource().getType())
        .containsOnly(VariableOperationType.API);
  }

  private static long deploy(final BpmnModelInstance process) {
    return ENGINE
        .deployment()
        .withXmlResource(process)
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private static long evaluate(
      final long processDefinitionKey, final Map<String, Object> variables) {
    return ENGINE
        .conditionalEvaluation()
        .withProcessDefinitionKey(processDefinitionKey)
        .withVariables(variables)
        .evaluate()
        .getValue()
        .getStartedProcessInstances()
        .getFirst()
        .getProcessInstanceKey();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  private static Record<ProcessInstanceRecordValue> startEvent(final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.START_EVENT)
        .getFirst();
  }

  /**
   * Returns the variable records of the process instance until it is completed. One evaluate
   * request can start several instances, so the records of the other instances are left out.
   */
  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .toList()
        .stream()
        .filter(record -> record.getValue().getProcessInstanceKey() == processInstanceKey)
        .filter(record -> record.getValue().getName().equals(name))
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
