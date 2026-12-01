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
 * Checks the source of the variables that the variable instructions of a process instance
 * modification write. The modification decides the value, so the source names the modification. No
 * element caused the write, so the source has no element, also when the instruction activates an
 * element.
 */
public final class ProcessInstanceModificationVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  /** The source of a modification: the operation, and no causing element. */
  private static final Tuple MODIFICATION_SOURCE =
      tuple(VariableOperationType.PROCESS_INSTANCE_MODIFICATION, -1L, "");

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceGlobalVariableOfActivateInstructionFromProcessInstanceModification() {
    // given
    final long processInstanceKey = createInstance();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("B")
        .withGlobalVariables(Map.of("x", 1))
        .modify();

    // then
    final var variable = variable(processInstanceKey, VariableIntent.CREATED, "x");
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable)).isEqualTo(MODIFICATION_SOURCE);
  }

  @Test
  public void shouldSourceLocalVariableOfActivateInstructionFromProcessInstanceModification() {
    // given
    final long processInstanceKey = createInstance();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("B")
        .withVariables("B", Map.of("x", 1))
        .modify();

    // then
    final var variable = variable(processInstanceKey, VariableIntent.CREATED, "x");
    assertThat(variable.getValue().getScopeKey())
        .isEqualTo(elementInstanceKey(processInstanceKey, "B"));
    assertThat(sourceOf(variable)).isEqualTo(MODIFICATION_SOURCE);
  }

  @Test
  public void shouldSourceVariableOfCreatedFlowScopeFromProcessInstanceModification() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("A")
                .subProcess(
                    "sub", sub -> sub.embeddedSubProcess().startEvent().userTask("B").endEvent())
                .endEvent()
                .done());

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("B")
        .withVariables("sub", Map.of("x", 1))
        .modify();

    // then
    final var variable = variable(processInstanceKey, VariableIntent.CREATED, "x");
    assertThat(variable.getValue().getScopeKey())
        .isEqualTo(elementInstanceKey(processInstanceKey, "sub"));
    assertThat(sourceOf(variable)).isEqualTo(MODIFICATION_SOURCE);
  }

  @Test
  public void shouldSourceVariableOfExistingFlowScopeFromProcessInstanceModification() {
    // given
    final long processInstanceKey =
        createInstance(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .subProcess(
                    "sub",
                    sub ->
                        sub.embeddedSubProcess()
                            .startEvent()
                            .userTask("B")
                            .userTask("C")
                            .endEvent())
                .endEvent()
                .done());

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("C")
        .withVariables("sub", Map.of("x", 1))
        .modify();

    // then
    final var variable = variable(processInstanceKey, VariableIntent.CREATED, "x");
    assertThat(variable.getValue().getScopeKey())
        .isEqualTo(elementInstanceKey(processInstanceKey, "sub"));
    assertThat(sourceOf(variable)).isEqualTo(MODIFICATION_SOURCE);
  }

  @Test
  public void shouldSourceUpdatedVariableFromProcessInstanceModification() {
    // given
    final long processInstanceKey = createInstance(Map.of("x", 0));

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("B")
        .withGlobalVariables(Map.of("x", 1))
        .modify();

    // then
    final var variable = variable(processInstanceKey, VariableIntent.UPDATED, "x");
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable)).isEqualTo(MODIFICATION_SOURCE);
  }

  @Test
  public void shouldSourceVariableOfMoveInstructionFromProcessInstanceModification() {
    // given
    final long processInstanceKey = createInstance();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .moveElements("A", "B")
        .withGlobalVariables(Map.of("x", 1))
        .modify();

    // then
    final var variable = variable(processInstanceKey, VariableIntent.CREATED, "x");
    assertThat(variable.getValue().getScopeKey()).isEqualTo(processInstanceKey);
    assertThat(sourceOf(variable)).isEqualTo(MODIFICATION_SOURCE);
  }

  @Test
  public void shouldWriteVariableOfModificationUnderRequesterIdentity() {
    // given
    final long processInstanceKey = createInstance();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .activateElement("B")
        .withGlobalVariables(Map.of("x", 1))
        .modify("alice");

    // then
    assertThat(variable(processInstanceKey, VariableIntent.CREATED, "x").getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "alice");
  }

  private long createInstance() {
    return createInstance(Map.of());
  }

  private long createInstance(final Map<String, Object> variables) {
    return createInstance(
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .userTask("A")
            .userTask("B")
            .endEvent()
            .done(),
        variables);
  }

  private long createInstance(final BpmnModelInstance process) {
    return createInstance(process, Map.of());
  }

  private long createInstance(
      final BpmnModelInstance process, final Map<String, Object> variables) {
    ENGINE.deployment().withXmlResource(process).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).withVariables(variables).create();
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  /**
   * Returns the first variable record of the intent and name. The instance has no variable x when
   * the modification creates it, and x = 0 when the modification updates it, so the first record of
   * the intent is the one the modification wrote.
   */
  private static Record<VariableRecordValue> variable(
      final long processInstanceKey, final VariableIntent intent, final String name) {
    return RecordingExporter.variableRecords(intent)
        .withProcessInstanceKey(processInstanceKey)
        .withName(name)
        .getFirst();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
