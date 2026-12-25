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
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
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
 * Checks the source of the variables that the completion of a native user task writes. The source
 * names the operation, and the user task that caused the write. Without output mappings, the values
 * of the user go straight up. With output mappings, the engine first sets the values on the task
 * itself, then writes the results of the mappings.
 */
public final class UserTaskVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String listenerType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceValuesWithoutOutputMappingsFromUserTaskCompletionAndTheTask() {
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
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("approved", true).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(record -> record.getValue().getScopeKey(), UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey,
                tuple(VariableOperationType.USER_TASK_COMPLETION, taskKey, "task")));
  }

  @Test
  public void shouldSourceValueThatUpdatesATaskLocalVariableFromUserTaskCompletionAndTheTask() {
    // given a task with an input mapping, so the task has a local variable of its own
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", t -> t.zeebeUserTask().zeebeInputExpression("=1", "amount"))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when the value updates that local variable instead of creating one on the process
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("amount", 2).complete();

    // then
    final var update =
        RecordingExporter.variableRecords(VariableIntent.UPDATED)
            .withProcessInstanceKey(processInstanceKey)
            .withName("amount")
            .getFirst();
    assertThat(update.getValue().getScopeKey()).isEqualTo(taskKey);
    assertThat(sourceOf(update))
        .isEqualTo(tuple(VariableOperationType.USER_TASK_COMPLETION, taskKey, "task"));
  }

  @Test
  public void shouldSourceLocalValuesAndMappedResultsWithTheirOwnTypesAndTheTask() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(
                    "task", t -> t.zeebeUserTask().zeebeOutputExpression("approved", "result"))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("approved", true).complete();

    // then the values are set on the task, and the mapped result goes to the process
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(record -> record.getValue().getScopeKey(), UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                taskKey, tuple(VariableOperationType.USER_TASK_COMPLETION_LOCAL, taskKey, "task")));
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(record -> record.getValue().getScopeKey(), UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey,
                tuple(VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING, taskKey, "task")));
  }

  @Test
  public void shouldSourceLocalValuesAndMappedResultsOfMultiInstanceFromTheInnerInstance() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(
                    "task",
                    t ->
                        t.zeebeUserTask()
                            .zeebeOutputExpression("approved", "result")
                            .multiInstance(
                                m ->
                                    m.sequential()
                                        .zeebeInputCollectionExpression("[1,2]")
                                        .zeebeInputElement("item")))
                .endEvent()
                .done());

    // when
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("approved", 10).complete();
    final long secondTaskKey =
        RecordingExporter.userTaskRecords(UserTaskIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .skip(1)
            .getFirst()
            .getKey();
    ENGINE.userTask().withKey(secondTaskKey).withVariable("approved", 20).complete();

    // then each inner instance causes its own write, and the mapped results end up on the process
    final var innerInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.USER_TASK)
            .limit(2)
            .map(Record::getKey)
            .toList();
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                VariableOperationType.USER_TASK_COMPLETION_LOCAL, innerInstanceKeys.get(0), "task"),
            tuple(
                VariableOperationType.USER_TASK_COMPLETION_LOCAL,
                innerInstanceKeys.get(1),
                "task"));
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(record -> record.getValue().getScopeKey(), UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey,
                tuple(
                    VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING,
                    innerInstanceKeys.get(0),
                    "task")),
            tuple(
                processInstanceKey,
                tuple(
                    VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING,
                    innerInstanceKeys.get(1),
                    "task")));
  }

  @Test
  public void shouldSourceValuesFromUserTaskCompletionWhenACompletingListenerDelaysThem() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(
                    "task",
                    t ->
                        t.zeebeUserTask().zeebeTaskListener(l -> l.completing().type(listenerType)))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when the listener job completes last, which applies the values of the user
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("approved", true).complete();
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.USER_TASK_COMPLETION, taskKey, "task"));
  }

  @Test
  public void shouldSourceLocalValuesAndMappedResultsWhenACompletingListenerDelaysThem() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(
                    "task",
                    t ->
                        t.zeebeUserTask()
                            .zeebeTaskListener(l -> l.completing().type(listenerType))
                            .zeebeOutputExpression("approved", "result"))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("approved", true).complete();
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.USER_TASK_COMPLETION_LOCAL, taskKey, "task"));
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING, taskKey, "task"));
  }

  @Test
  public void shouldSourceMappedResultFromTheOutputMappingWhenTheUserSendsNoValues() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(
                    "task", t -> t.zeebeUserTask().zeebeOutputExpression("=\"done\"", "result"))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE.userTask().ofInstance(processInstanceKey).complete();

    // then
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(VariableOperationType.USER_TASK_COMPLETION_OUTPUT_MAPPING, taskKey, "task"));
  }

  @Test
  public void shouldSourceValuesOfMultiInstanceWithoutOutputMappingsFromTheInnerInstance() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask(
                    "task",
                    t ->
                        t.zeebeUserTask()
                            .multiInstance(
                                m ->
                                    m.sequential()
                                        .zeebeInputCollectionExpression("[1,2]")
                                        .zeebeInputElement("item")))
                .endEvent()
                .done());

    // when
    ENGINE.userTask().ofInstance(processInstanceKey).withVariable("approved", 10).complete();
    final long secondTaskKey =
        RecordingExporter.userTaskRecords(UserTaskIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .skip(1)
            .getFirst()
            .getKey();
    ENGINE.userTask().withKey(secondTaskKey).withVariable("approved", 20).complete();

    // then each inner instance causes its own write
    final var innerInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.USER_TASK)
            .limit(2)
            .map(Record::getKey)
            .toList();
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(VariableOperationType.USER_TASK_COMPLETION, innerInstanceKeys.get(0), "task"),
            tuple(VariableOperationType.USER_TASK_COMPLETION, innerInstanceKeys.get(1), "task"));
  }

  /** The job completion and the output mapping of a job-based user task keep their types. */
  @Test
  public void shouldKeepTheTypesOfAJobBasedUserTask() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task", t -> t.zeebeOutputExpression("approved", "result"))
                .endEvent()
                .done());
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(Protocol.USER_TASK_JOB_TYPE)
        .withVariable("approved", true)
        .complete();

    // then
    assertThat(variableRecords(processInstanceKey, "approved"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.JOB_COMPLETION, taskKey, "task"));
    assertThat(variableRecords(processInstanceKey, "result"))
        .extracting(UserTaskVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.OUTPUT_MAPPING, taskKey, "task"));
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

  /** Returns the variable records of the given name until the process instance is completed. */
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
