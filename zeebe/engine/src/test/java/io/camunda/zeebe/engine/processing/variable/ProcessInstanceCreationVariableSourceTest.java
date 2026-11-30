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
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that a create process instance request sends. The request
 * decides the value, so the source names the creation. No element caused the write, so the source
 * has no element.
 */
public final class ProcessInstanceCreationVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  /** The source of a creation: the operation, and no causing element. */
  private static final Tuple CREATION_SOURCE =
      tuple(VariableOperationType.PROCESS_INSTANCE_CREATION, -1L, "");

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceVariableOfCreatedInstanceFromProcessInstanceCreation() {
    // given
    deployProcess();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("x", 1).create();

    // then
    final var variable = createdVariable(processInstanceKey, "x");
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable)).isEqualTo(CREATION_SOURCE);
  }

  @Test
  public void shouldSourceVariableOfInstanceCreatedWithResultFromProcessInstanceCreation() {
    // given
    deployProcess();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("x", 1)
            .withResult()
            .create();

    // then
    final var variable = createdVariable(processInstanceKey, "x");
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable)).isEqualTo(CREATION_SOURCE);
  }

  @Test
  public void shouldWriteVariableOfCreatedInstanceUnderCreatorIdentity() {
    // given
    deployProcess();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("x", 1).create("alice");

    // then
    assertThat(createdVariable(processInstanceKey, "x").getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "alice");
  }

  @Test
  public void shouldWriteVariableOfInstanceCreatedWithResultUnderCreatorIdentity() {
    // given
    deployProcess();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("x", 1)
            .withResult()
            .create("alice");

    // then
    assertThat(createdVariable(processInstanceKey, "x").getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "alice");
  }

  private void deployProcess() {
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId).startEvent().userTask("task").endEvent().done())
        .deploy();
  }

  private static Record<VariableRecordValue> createdVariable(
      final long processInstanceKey, final String name) {
    return RecordingExporter.variableRecords(VariableIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withName(name)
        .getFirst();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
