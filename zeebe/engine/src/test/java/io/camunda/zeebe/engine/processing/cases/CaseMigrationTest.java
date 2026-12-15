/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import static io.camunda.zeebe.engine.processing.processinstance.migration.MigrationTestUtil.extractProcessDefinitionKeyByProcessId;
import static io.camunda.zeebe.protocol.record.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceMigrationIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.DeploymentRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Verifies that a root process instance cannot be migrated across the case boundary, while child
 * process instances, which never have a case, and cases between case-marked definitions migrate.
 */
public final class CaseMigrationTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String TITLE_VARIABLE = "loanTitle";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldRejectMigrationOfCaseToDefinitionWithoutCase() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    deploy(caseProcess(sourceId));
    final long targetKey = deployAndGetKey(plainProcess(targetId), targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrateExpectingRejection(processInstanceKey, targetKey);

    // then
    assertThat(
            RecordingExporter.processInstanceMigrationRecords().onlyCommandRejections().getFirst())
        .hasIntent(ProcessInstanceMigrationIntent.MIGRATE)
        .hasRejectionType(RejectionType.INVALID_ARGUMENT)
        .hasRejectionReason(
            String.format(
                "Expected to migrate process instance '%d' to process definition '%d' but the process instance has a case and the target process definition has no case marker. A case can only be migrated to a process definition with a case marker.",
                processInstanceKey, targetKey))
        .hasKey(processInstanceKey);
  }

  @Test
  public void shouldRejectMigrationOfInstanceWithoutCaseToCaseDefinition() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    deploy(plainProcess(sourceId));
    final long targetKey = deployAndGetKey(caseProcess(targetId), targetId);
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(sourceId).create();

    // when
    migrateExpectingRejection(processInstanceKey, targetKey);

    // then
    assertThat(
            RecordingExporter.processInstanceMigrationRecords().onlyCommandRejections().getFirst())
        .hasIntent(ProcessInstanceMigrationIntent.MIGRATE)
        .hasRejectionType(RejectionType.INVALID_ARGUMENT)
        .hasRejectionReason(
            String.format(
                "Expected to migrate process instance '%d' to process definition '%d' but the target process definition has a case marker and the process instance has no case. A root process instance without a case cannot be migrated to a process definition with a case marker.",
                processInstanceKey, targetKey))
        .hasKey(processInstanceKey);
  }

  @Test
  public void shouldMigrateCaseToCaseDefinition() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    deploy(caseProcess(sourceId));
    final long targetKey = deployAndGetKey(caseProcess(targetId), targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrate(processInstanceKey, targetKey);

    // then
    assertThat(
            RecordingExporter.processInstanceMigrationRecords(
                    ProcessInstanceMigrationIntent.MIGRATED)
                .withProcessInstanceKey(processInstanceKey)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldMigrateChildInstanceFromCaseDefinitionToDefinitionWithoutCase() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var sourceChildId = Strings.newRandomValidBpmnId();
    final var targetChildId = Strings.newRandomValidBpmnId();
    deploy(caseProcess(sourceChildId));
    final long targetKey = deployAndGetKey(plainProcess(targetChildId), targetChildId);
    final long childKey = createChildInstance(parentId, sourceChildId);

    // when
    migrate(childKey, targetKey);

    // then
    assertThat(
            RecordingExporter.processInstanceMigrationRecords(
                    ProcessInstanceMigrationIntent.MIGRATED)
                .withProcessInstanceKey(childKey)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldMigrateChildInstanceToCaseDefinition() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var sourceChildId = Strings.newRandomValidBpmnId();
    final var targetChildId = Strings.newRandomValidBpmnId();
    deploy(plainProcess(sourceChildId));
    final long targetKey = deployAndGetKey(caseProcess(targetChildId), targetChildId);
    final long childKey = createChildInstance(parentId, sourceChildId);

    // when
    migrate(childKey, targetKey);

    // then
    final var migrated =
        RecordingExporter.processInstanceMigrationRecords(ProcessInstanceMigrationIntent.MIGRATED)
            .withProcessInstanceKey(childKey)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == migrated.getPosition())
                .withValueType(ValueType.CASE)
                .withIntent(CaseIntent.CREATED)
                .asList())
        .describedAs("a child process instance never gets a case")
        .isEmpty();
  }

  private static void migrate(final long processInstanceKey, final long targetKey) {
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .migration()
        .withTargetProcessDefinitionKey(targetKey)
        .addMappingInstruction("task", "task")
        .migrate();
  }

  private static void migrateExpectingRejection(
      final long processInstanceKey, final long targetKey) {
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .migration()
        .withTargetProcessDefinitionKey(targetKey)
        .addMappingInstruction("task", "task")
        .expectRejection()
        .migrate();
  }

  private static long createCaseInstance(final String processId) {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable(TITLE_VARIABLE, "migrated case")
        .create();
  }

  /** Creates a parent instance that calls {@code childId}, and returns the child's key. */
  private static long createChildInstance(final String parentId, final String childId) {
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity("callActivity", c -> c.zeebeProcessId(childId))
            .endEvent()
            .done());
    final long parentKey = ENGINE.processInstance().ofBpmnProcessId(parentId).create();
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withParentProcessInstanceKey(parentKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst()
        .getKey();
  }

  private static void deploy(final BpmnModelInstance model) {
    ENGINE.deployment().withXmlResource(model).deploy();
  }

  private static long deployAndGetKey(final BpmnModelInstance model, final String processId) {
    final Record<DeploymentRecordValue> deployment =
        ENGINE.deployment().withXmlResource(model).deploy();
    return extractProcessDefinitionKeyByProcessId(deployment, processId);
  }

  private static BpmnModelInstance plainProcess(final String processId) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .serviceTask("task", task -> task.zeebeJobType(processId))
        .endEvent()
        .done();
  }

  /** A case-marked process with the stage {@code stage-a}, waiting at the service task. */
  private static BpmnModelInstance caseProcess(final String processId) {
    return Bpmn.createExecutableProcess(processId)
        .zeebeCase("=" + TITLE_VARIABLE)
        .startEvent()
        .subProcess(
            "stage-a",
            stage ->
                stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
        .serviceTask("task", task -> task.zeebeJobType(processId))
        .endEvent()
        .done();
  }
}
