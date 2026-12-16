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
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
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
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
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
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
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
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceChildId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceChildId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetChildId)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetChildId))
            .endEvent()
            .done();
    final var parentProcess =
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity("callActivity", c -> c.zeebeProcessId(sourceChildId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetChildId);
    ENGINE.deployment().withXmlResource(parentProcess).deploy();
    final long parentKey = ENGINE.processInstance().ofBpmnProcessId(parentId).create();
    final long childKey = awaitChildInstanceKey(parentKey);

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
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceChildId)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(sourceChildId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetChildId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetChildId))
            .endEvent()
            .done();
    final var parentProcess =
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity("callActivity", c -> c.zeebeProcessId(sourceChildId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetChildId);
    ENGINE.deployment().withXmlResource(parentProcess).deploy();
    final long parentKey = ENGINE.processInstance().ofBpmnProcessId(parentId).create();
    final long childKey = awaitChildInstanceKey(parentKey);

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

  private static long awaitChildInstanceKey(final long parentKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withParentProcessInstanceKey(parentKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst()
        .getKey();
  }

  private static long deployAndGetKey(final BpmnModelInstance model, final String processId) {
    final Record<DeploymentRecordValue> deployment =
        ENGINE.deployment().withXmlResource(model).deploy();
    return extractProcessDefinitionKeyByProcessId(deployment, processId);
  }
}
