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
 * Checks the source of the variables that the completion of an execution listener job writes. The
 * causing element is the element that owns the listener. For a {@code beforeAll} listener, that is
 * the multi-instance body.
 */
public final class ExecutionListenerVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();
  private final String listenerType = Strings.newRandomValidBpmnId();
  private final String secondListenerType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceVariableOfStartListenerFromExecutionListenerCompletion() {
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
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(taskKey);
    assertThat(sourceOf(variable))
        .isEqualTo(tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, taskKey, "task"));
  }

  @Test
  public void shouldSourceUpdatedVariableOfSecondStartListenerFromExecutionListenerCompletion() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .zeebeStartExecutionListener(listenerType)
                            .zeebeStartExecutionListener(secondListenerType))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // when
    completeListenerWithVariable(processInstanceKey, secondListenerType, 2);

    // then
    final var expectedSource =
        tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, taskKey, "task");
    assertThat(variableRecords(processInstanceKey, "x", 2))
        .extracting(Record::getIntent, ExecutionListenerVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(VariableIntent.CREATED, expectedSource),
            tuple(VariableIntent.UPDATED, expectedSource));
  }

  @Test
  public void shouldSourceVariableOfEndListenerFromExecutionListenerCompletion() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task", t -> t.zeebeJobType(jobType).zeebeEndExecutionListener(listenerType))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, taskKey, "task"));
  }

  @Test
  public void shouldKeepJobCompletionSourceOfTaskJobWhenEndListenerWritesVariable() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task", t -> t.zeebeJobType(jobType).zeebeEndExecutionListener(listenerType))
                .endEvent()
                .done());
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).withVariable("y", 1).complete();

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 2);

    // then
    assertThat(
            RecordingExporter.variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limit(2)
                .toList())
        .extracting(
            record -> record.getValue().getName(),
            record -> record.getValue().getSource().getType())
        .containsExactly(
            tuple("y", VariableOperationType.JOB_COMPLETION),
            tuple("x", VariableOperationType.EXECUTION_LISTENER_COMPLETION));
  }

  @Test
  public void shouldSourceVariableOfProcessStartListenerFromExecutionListenerCompletion() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .zeebeStartExecutionListener(listenerType)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(
            tuple(
                VariableOperationType.EXECUTION_LISTENER_COMPLETION,
                processInstanceKey,
                processId));
  }

  @Test
  public void shouldSourceVariableOfProcessEndListenerFromExecutionListenerCompletion() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .zeebeEndExecutionListener(listenerType)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(
            tuple(
                VariableOperationType.EXECUTION_LISTENER_COMPLETION,
                processInstanceKey,
                processId));
  }

  @Test
  public void shouldSourceVariableOfProcessCancelListenerFromExecutionListenerCompletion() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .zeebeCancelExecutionListener(listenerType)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    ENGINE.processInstance().withInstanceKey(processInstanceKey).expectTerminating().cancel();

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(
            tuple(
                VariableOperationType.EXECUTION_LISTENER_COMPLETION,
                processInstanceKey,
                processId));
  }

  @Test
  public void shouldSourceVariableOfBeforeAllListenerFromMultiInstanceBody() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .zeebeBeforeAllExecutionListener(listenerType)
                            .multiInstance(
                                m -> m.parallel().zeebeInputCollectionExpression("items")))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", List.of(1))
            .create();
    final long bodyKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .getFirst()
            .getKey();

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(bodyKey);
    assertThat(sourceOf(variable))
        .isEqualTo(tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, bodyKey, "task"));
  }

  @Test
  public void shouldSourceVariableOfStartListenerFromInnerInstanceOfMultiInstance() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(jobType)
                            .zeebeStartExecutionListener(listenerType)
                            .multiInstance(
                                m -> m.parallel().zeebeInputCollectionExpression("items")))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", List.of(1))
            .create();
    final long innerInstanceKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .getFirst()
            .getKey();

    // when
    completeListenerWithVariable(processInstanceKey, listenerType, 1);

    // then
    final var variable = variableRecords(processInstanceKey, "x", 1).getFirst();
    assertThat(variable.getValue().getScopeKey()).isEqualTo(innerInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(
            tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, innerInstanceKey, "task"));
  }

  @Test
  public void shouldApplyVariableUnderListenerWorkerIdentity() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task", t -> t.zeebeJobType(jobType).zeebeStartExecutionListener(listenerType))
                .endEvent()
                .done());

    // when
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(listenerType)
        .withVariable("x", 1)
        .complete("listener-worker");

    // then
    assertThat(variableRecords(processInstanceKey, "x", 1).getFirst().getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "listener-worker");
  }

  private long createInstance(final BpmnModelInstance process) {
    ENGINE.deployment().withXmlResource(process).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  private static void completeListenerWithVariable(
      final long processInstanceKey, final String type, final int value) {
    ENGINE.job().ofInstance(processInstanceKey).withType(type).withVariable("x", value).complete();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name, final int count) {
    return RecordingExporter.variableRecords()
        .withProcessInstanceKey(processInstanceKey)
        .withName(name)
        .limit(count)
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
