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
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Map;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that a set variables request writes. A request on a user task
 * with updating task listeners is applied only when the last listener job completes. The source of
 * those variables names the listener completion, and not the request.
 */
public final class SetVariablesVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final long NO_ELEMENT_INSTANCE = -1L;
  private static final String NO_ELEMENT_ID = "";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String listenerType = Strings.newRandomValidBpmnId();
  private final String secondListenerType = Strings.newRandomValidBpmnId();
  private final String variableName = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceVariableOfSetVariablesRequestFromApi() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", t -> t.zeebeUserTask())
                .endEvent()
                .done());

    // when
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Map.of(variableName, 1)).update();

    // then
    assertThat(sourceOf(createdVariable(processInstanceKey)))
        .isEqualTo(sourceWithoutElement(VariableOperationType.API));
  }

  @Test
  public void shouldSourceVariableSetOnUserTaskWithoutListenersFromApi() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", t -> t.zeebeUserTask())
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE
        .variables()
        .ofScope(taskKey)
        .withDocument(Map.of(variableName, 1))
        .withLocalSemantic()
        .update();

    // then
    assertThat(sourceOf(createdVariable(processInstanceKey)))
        .isEqualTo(sourceWithoutElement(VariableOperationType.API));
  }

  @Test
  public void shouldSourceLocalVariableAppliedAfterUpdatingListenerFromTaskListenerCompletion() {
    // given
    final long processInstanceKey = createInstance(processWithUpdatingListeners(listenerType));
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    ENGINE
        .variables()
        .ofScope(taskKey)
        .withDocument(Map.of(variableName, 1))
        .withLocalSemantic()
        .expectUpdating()
        .update();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    final var variable = createdVariable(processInstanceKey);
    assertThat(variable.getValue().getScopeKey()).isEqualTo(taskKey);
    assertThat(sourceOf(variable))
        .isEqualTo(sourceWithoutElement(VariableOperationType.TASK_LISTENER_COMPLETION));
  }

  @Test
  public void
      shouldSourcePropagatedVariableAppliedAfterUpdatingListenerFromTaskListenerCompletion() {
    // given
    final long processInstanceKey = createInstance(processWithUpdatingListeners(listenerType));
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    ENGINE
        .variables()
        .ofScope(taskKey)
        .withDocument(Map.of(variableName, 1))
        .withPropagateSemantic()
        .expectUpdating()
        .update();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    final var variable = createdVariable(processInstanceKey);
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(sourceWithoutElement(VariableOperationType.TASK_LISTENER_COMPLETION));
  }

  @Test
  public void shouldSourceUpdatedVariableAppliedAfterUpdatingListenerFromTaskListenerCompletion() {
    // given
    ENGINE.deployment().withXmlResource(processWithUpdatingListeners(listenerType)).deploy();
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable(variableName, 0).create();
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    ENGINE
        .variables()
        .ofScope(taskKey)
        .withDocument(Map.of(variableName, 1))
        .withPropagateSemantic()
        .expectUpdating()
        .update();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    final var variable = updatedVariable(processInstanceKey);
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable))
        .isEqualTo(sourceWithoutElement(VariableOperationType.TASK_LISTENER_COMPLETION));
  }

  @Test
  public void shouldApplyVariableAfterUpdatingListenerUnderListenerWorkerIdentity() {
    // given
    final long processInstanceKey = createInstance(processWithUpdatingListeners(listenerType));
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    ENGINE
        .variables()
        .ofScope(taskKey)
        .withDocument(Map.of(variableName, 1))
        .withLocalSemantic()
        .expectUpdating()
        .update("alice");

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete("listener-worker");

    // then
    assertThat(createdVariable(processInstanceKey).getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "listener-worker");
  }

  @Test
  public void shouldApplyVariableAfterLastUpdatingListenerUnderIdentityOfItsWorker() {
    // given
    final long processInstanceKey =
        createInstance(processWithUpdatingListeners(listenerType, secondListenerType));
    final long taskKey = elementInstanceKey(processInstanceKey, "task");
    ENGINE
        .variables()
        .ofScope(taskKey)
        .withDocument(Map.of(variableName, 1))
        .withLocalSemantic()
        .expectUpdating()
        .update("alice");

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete("first-worker");
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(secondListenerType)
        .complete("second-worker");

    // then
    final var secondListenerJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(secondListenerType)
            .getFirst();
    final var variable = createdVariable(processInstanceKey);
    assertThat(variable.getPosition())
        .describedAs("Expect the variable to be applied after the last listener job is created")
        .isGreaterThan(secondListenerJob.getPosition());
    assertThat(sourceOf(variable))
        .isEqualTo(sourceWithoutElement(VariableOperationType.TASK_LISTENER_COMPLETION));
    assertThat(variable.getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "second-worker");
  }

  private BpmnModelInstance processWithUpdatingListeners(final String... listenerTypes) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .userTask(
            "task",
            t -> {
              t.zeebeUserTask();
              for (final String type : listenerTypes) {
                t.zeebeTaskListener(l -> l.updating().type(type));
              }
            })
        .endEvent()
        .done();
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

  private Record<VariableRecordValue> createdVariable(final long processInstanceKey) {
    return RecordingExporter.variableRecords(VariableIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withName(variableName)
        .getFirst();
  }

  private Record<VariableRecordValue> updatedVariable(final long processInstanceKey) {
    return RecordingExporter.variableRecords(VariableIntent.UPDATED)
        .withProcessInstanceKey(processInstanceKey)
        .withName(variableName)
        .getFirst();
  }

  private static Tuple sourceWithoutElement(final VariableOperationType type) {
    return tuple(type, NO_ELEMENT_INSTANCE, NO_ELEMENT_ID);
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
