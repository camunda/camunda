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
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceMigrationIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.DeploymentRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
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

  @Test
  public void shouldMigrateCaseToTargetDefinition() {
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
    final var events = migrationEvents(processInstanceKey);
    assertThat(events)
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    final var caseRecord = (CaseRecordValue) events.getFirst().getValue();
    assertThat(caseRecord.getProcessDefinitionKey()).isEqualTo(targetKey);
    assertThat(caseRecord.getBpmnProcessId()).isEqualTo(targetId);
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            r -> r.getValue().getElementId(),
            r -> r.getValue().getState(),
            r -> r.getValue().getProcessDefinitionKey(),
            r -> r.getValue().getBpmnProcessId())
        .containsExactly(tuple("stage-a", CaseStageState.COMPLETED, targetKey, targetId));
  }

  @Test
  public void shouldCreateStageAddedInTarget() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrate(processInstanceKey, targetKey);

    // then
    assertThat(migrationEvents(processInstanceKey))
        .describedAs("the new stage is created after the case, before the migration is done")
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.CREATED, "stage-b", CaseStageState.NOT_STARTED));
  }

  @Test
  public void shouldDeleteStageRemovedInTarget() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-c",
                stage ->
                    stage
                        .name("Stage stage-c")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrate(processInstanceKey, targetKey);

    // then
    assertThat(migrationEvents(processInstanceKey))
        .describedAs("removed stages are deleted before the target stages are written")
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-b", CaseStageState.NOT_STARTED),
            tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.CREATED, "stage-c", CaseStageState.NOT_STARTED));
  }

  @Test
  public void shouldDeleteCompletedStageRemovedInTarget() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrate(processInstanceKey, targetKey);

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.COMPLETED));
  }

  @Test
  public void shouldUpdateChangedStageDefinition() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage.name("Stage B").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Renamed stage A")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrate(processInstanceKey, targetKey);

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            r -> r.getValue().getElementId(),
            r -> r.getValue().getName(),
            r -> r.getValue().isAlternative(),
            r -> r.getValue().isStart(),
            r -> r.getValue().getNextStageIds())
        .containsExactly(
            tuple("stage-b", "Stage B", false, true, List.of("stage-a")),
            tuple("stage-a", "Renamed stage A", false, false, List.of()));
  }

  @Test
  public void shouldCarryStateOfCompletedStageWithMappingInstruction() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrateMapped(processInstanceKey, targetKey, "task", "task", "stage-a", "stage-b");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.CREATED, "stage-b", CaseStageState.COMPLETED));
  }

  @Test
  public void shouldActivateStageWithAnotherElementIdAndCompleteItLater() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    final long jobKey = awaitJobKey(processInstanceKey, "stage-a-task");

    // when
    migrateMapped(
        processInstanceKey, targetKey, "stage-a", "stage-b", "stage-a-task", "stage-b-task");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.ACTIVE),
            tuple(CaseStageIntent.CREATED, "stage-b", CaseStageState.ACTIVE));

    // when the job of the migrated stage completes
    ENGINE.job().withKey(jobKey).complete();

    // then the stage hook finds the stage under its target element id
    assertThat(awaitStage(processInstanceKey, CaseStageIntent.COMPLETED))
        .extracting(CaseStageRecordValue::getElementId, CaseStageRecordValue::getState)
        .containsExactly("stage-b", CaseStageState.COMPLETED);
  }

  @Test
  public void shouldActivateStageWithAnotherElementIdAndTerminateItLater() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");
    migrateMapped(
        processInstanceKey, targetKey, "stage-a", "stage-b", "stage-a-task", "stage-b-task");

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertThat(awaitStage(processInstanceKey, CaseStageIntent.TERMINATED))
        .extracting(CaseStageRecordValue::getElementId, CaseStageRecordValue::getState)
        .containsExactly("stage-b", CaseStageState.TERMINATED);
  }

  @Test
  public void shouldTerminateStageWhoseInstanceMovedToAnotherStage() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");

    // when
    migrateMapped(
        processInstanceKey, targetKey, "stage-a", "stage-b", "stage-a-task", "stage-b-task");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.TERMINATED),
            tuple(CaseStageIntent.MIGRATED, "stage-b", CaseStageState.ACTIVE));
  }

  @Test
  public void shouldDeleteActiveStageMappedOntoPlainSubProcess() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "plain",
                subProcess ->
                    subProcess
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("plain-task", task -> task.zeebeJobType("plain-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");

    // when
    migrateMapped(processInstanceKey, targetKey, "stage-a", "plain", "stage-a-task", "plain-task");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.ACTIVE));
  }

  @Test
  public void shouldActivateStageWhenPlainSubProcessMappedOntoIt() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "plain",
                subProcess ->
                    subProcess
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("plain-task", task -> task.zeebeJobType("plain-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "plain-task");

    // when
    migrateMapped(processInstanceKey, targetKey, "plain", "stage-a", "plain-task", "stage-a-task");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.CREATED, "stage-a", CaseStageState.ACTIVE));
  }

  @Test
  public void shouldCarryCompletedStateWhenMergingStages() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var stageB =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent());
    stageB
        .boundaryEvent("interrupted", boundary -> boundary.cancelActivity(true).signal(signalName))
        .serviceTask("task", task -> task.zeebeJobType(sourceId))
        .endEvent();
    final var sourceProcess = stageB.endEvent().done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-c",
                stage ->
                    stage
                        .name("Stage stage-c")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-b-task");
    ENGINE.signal().withSignalName(signalName).broadcast();
    awaitStage(processInstanceKey, CaseStageIntent.TERMINATED);
    awaitJobKey(processInstanceKey, sourceId);

    // when
    migrateMapped(
        processInstanceKey, targetKey, "task", "task", "stage-a", "stage-c", "stage-b", "stage-c");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.DELETED, "stage-b", CaseStageState.TERMINATED),
            tuple(CaseStageIntent.CREATED, "stage-c", CaseStageState.COMPLETED));
  }

  @Test
  public void shouldCarryTerminatedStateWhenMergingTerminatedStages() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var signalA = Strings.newRandomValidBpmnId();
    final var signalB = Strings.newRandomValidBpmnId();
    final var stageA =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent());
    final var stageB =
        stageA
            .boundaryEvent(
                "a-interrupted", boundary -> boundary.cancelActivity(true).signal(signalA))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent());
    stageB
        .boundaryEvent("b-interrupted", boundary -> boundary.cancelActivity(true).signal(signalB))
        .serviceTask("task", task -> task.zeebeJobType(sourceId))
        .endEvent();
    stageB.endEvent();
    final var sourceProcess = stageA.endEvent().done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-c",
                stage ->
                    stage
                        .name("Stage stage-c")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");
    ENGINE.signal().withSignalName(signalA).broadcast();
    awaitJobKey(processInstanceKey, "stage-b-task");
    ENGINE.signal().withSignalName(signalB).broadcast();
    awaitJobKey(processInstanceKey, sourceId);

    // when
    migrateMapped(
        processInstanceKey, targetKey, "task", "task", "stage-a", "stage-c", "stage-b", "stage-c");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.TERMINATED),
            tuple(CaseStageIntent.DELETED, "stage-b", CaseStageState.TERMINATED),
            tuple(CaseStageIntent.CREATED, "stage-c", CaseStageState.TERMINATED));
  }

  @Test
  public void shouldKeepCompletedStageWhenTerminatedStageMappedOntoIt() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var stageA =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent());
    stageA
        .boundaryEvent("interrupted", boundary -> boundary.cancelActivity(true).signal(signalName))
        .serviceTask("task", task -> task.zeebeJobType(sourceId))
        .endEvent();
    final var sourceProcess = stageA.endEvent().done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");
    ENGINE.signal().withSignalName(signalName).broadcast();
    awaitJobKey(processInstanceKey, sourceId);

    // when
    migrateMapped(processInstanceKey, targetKey, "task", "task", "stage-a", "stage-b");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.TERMINATED),
            tuple(CaseStageIntent.MIGRATED, "stage-b", CaseStageState.COMPLETED));
  }

  @Test
  public void shouldNotCarryStateOfNotStartedStageWithMappingInstruction() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrateMapped(processInstanceKey, targetKey, "task", "task", "stage-a", "stage-b");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.MIGRATED, "stage-b", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.NOT_STARTED));
  }

  @Test
  public void shouldRewriteStageWhenMigratingToSameDefinition() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var process =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(processId))
            .endEvent()
            .done();
    final long definitionKey = deployAndGetKey(process, processId);
    final long processInstanceKey = createCaseInstance(processId);

    // when
    migrate(processInstanceKey, definitionKey);

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
  }

  @Test
  public void shouldKeepStageNotStartedWhenMappedInstanceIsActivating() {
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
                    stage
                        .zeebeInputExpression("=assert(missingVar, missingVar != null)", "input")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .zeebeInputExpression("=assert(missingVar, missingVar != null)", "input")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when
    migrateMapped(processInstanceKey, targetKey, "stage-a", "stage-b");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.NOT_STARTED),
            tuple(CaseStageIntent.CREATED, "stage-b", CaseStageState.NOT_STARTED));

    // when the instance can activate
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Map.of("missingVar", 1)).update();
    ENGINE.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();

    // then the stage hook activates the stage under its target element id
    assertThat(awaitStage(processInstanceKey, CaseStageIntent.ACTIVATED))
        .extracting(CaseStageRecordValue::getElementId, CaseStageRecordValue::getState)
        .containsExactly("stage-b", CaseStageState.ACTIVE);
  }

  @Test
  public void shouldNotWriteCaseEventsForChildInstance() {
    // given
    final var parentId = Strings.newRandomValidBpmnId();
    final var sourceChildId = Strings.newRandomValidBpmnId();
    final var targetChildId = Strings.newRandomValidBpmnId();
    final var parentProcess =
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity("callActivity", c -> c.zeebeProcessId(sourceChildId))
            .endEvent()
            .done();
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
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage.name("Stage A").zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetChildId))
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
    assertThat(migrationEvents(childKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
  }

  @Test
  public void shouldKeepActiveStageWhenCompletedStageMappedOntoIt() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-b-task", task -> task.zeebeJobType("stage-b-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-b-task");

    // when
    migrateMapped(
        processInstanceKey,
        targetKey,
        "stage-a",
        "stage-b",
        "stage-b",
        "stage-b",
        "stage-b-task",
        "stage-b-task");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.DELETED, "stage-a", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.MIGRATED, "stage-b", CaseStageState.ACTIVE));

    // when the stage terminates later
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then the completed state carried by the instruction is dropped
    assertThat(awaitStage(processInstanceKey, CaseStageIntent.TERMINATED))
        .extracting(CaseStageRecordValue::getElementId, CaseStageRecordValue::getState)
        .containsExactly("stage-b", CaseStageState.TERMINATED);
  }

  @Test
  public void shouldKeepTerminatedStateOfStageWithoutMappingInstruction() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var stageA =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent());
    stageA
        .boundaryEvent("interrupted", boundary -> boundary.cancelActivity(true).signal(signalName))
        .serviceTask("task", task -> task.zeebeJobType(sourceId))
        .endEvent();
    final var sourceProcess = stageA.endEvent().done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");
    ENGINE.signal().withSignalName(signalName).broadcast();
    awaitJobKey(processInstanceKey, sourceId);

    // when
    migrateMapped(processInstanceKey, targetKey, "task", "task");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.TERMINATED));
  }

  @Test
  public void shouldKeepActiveStageActiveWhenMappedOntoItself() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");

    // when
    migrateMapped(
        processInstanceKey, targetKey, "stage-a", "stage-a", "stage-a-task", "stage-a-task");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.MIGRATED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple("stage-a", CaseStageState.ACTIVE));
  }

  @Test
  public void shouldTerminateActiveStageMappedOntoPlainSubProcessWhenStageIdExistsInTarget() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"))
                        .endEvent())
            .subProcess(
                "plain",
                subProcess ->
                    subProcess
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask("plain-task", task -> task.zeebeJobType("plain-task"))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, "stage-a-task");

    // when
    migrateMapped(processInstanceKey, targetKey, "stage-a", "plain", "stage-a-task", "plain-task");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.TERMINATED));
  }

  @Test
  public void shouldDropFinishedStateWhenStageMappedOntoNonStageElement() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .serviceTask("other", task -> task.zeebeJobType("other"))
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrateMapped(processInstanceKey, targetKey, "task", "task", "stage-a", "other");

    // then
    assertThat(migrationEvents(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsExactly(
            tuple(ValueType.CASE, CaseIntent.MIGRATED),
            tuple(ValueType.CASE_STAGE, CaseStageIntent.DELETED),
            tuple(ValueType.PROCESS_INSTANCE_MIGRATION, ProcessInstanceMigrationIntent.MIGRATED));
  }

  @Test
  public void shouldCopyCompletedStateToTargetStageAndKeepSourceStageCompleted() {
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
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrateMapped(processInstanceKey, targetKey, "task", "task", "stage-a", "stage-b");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(
            tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.COMPLETED),
            tuple(CaseStageIntent.MIGRATED, "stage-b", CaseStageState.COMPLETED));
  }

  @Test
  public void shouldKeepAdHocStageActiveWhenMappedOntoItself() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .adHocSubProcess(
                "stage-a",
                adHoc -> {
                  adHoc.zeebeStage();
                  adHoc.zeebeActiveElementsCollectionExpression("activateElements");
                  adHoc.serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"));
                })
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .adHocSubProcess(
                "stage-a",
                adHoc -> {
                  adHoc.zeebeStage();
                  adHoc.zeebeActiveElementsCollectionExpression("activateElements");
                  adHoc.serviceTask("stage-a-task", task -> task.zeebeJobType("stage-a-task"));
                })
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(sourceId)
            .withVariable(TITLE_VARIABLE, "migrated case")
            .withVariable("activateElements", List.of("stage-a-task"))
            .create();
    awaitJobKey(processInstanceKey, "stage-a-task");

    // when
    migrateMapped(
        processInstanceKey, targetKey, "stage-a", "stage-a", "stage-a-task", "stage-a-task");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.MIGRATED, "stage-a", CaseStageState.ACTIVE));
  }

  @Test
  public void shouldKeepEventSubProcessStageActiveWhenMappedOntoItself() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var source = Bpmn.createExecutableProcess(sourceId).zeebeCase("=" + TITLE_VARIABLE);
    source.eventSubProcess(
        "alternative",
        alternative ->
            alternative
                .zeebeStage(true)
                .startEvent()
                .interrupting(true)
                .signal(signalName)
                .serviceTask("alternative-task", task -> task.zeebeJobType("alternative-task"))
                .endEvent());
    final var sourceProcess =
        source
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .endEvent()
            .done();
    final var target = Bpmn.createExecutableProcess(targetId).zeebeCase("=" + TITLE_VARIABLE);
    target.eventSubProcess(
        "alternative",
        alternative ->
            alternative
                .zeebeStage(true)
                .startEvent()
                .interrupting(true)
                .signal(signalName)
                .serviceTask("alternative-task", task -> task.zeebeJobType("alternative-task"))
                .endEvent());
    final var targetProcess =
        target
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(sourceProcess).deploy();
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);
    awaitJobKey(processInstanceKey, sourceId);
    ENGINE.signal().withSignalName(signalName).broadcast();
    awaitJobKey(processInstanceKey, "alternative-task");

    // when
    migrateMapped(
        processInstanceKey,
        targetKey,
        "alternative",
        "alternative",
        "alternative-task",
        "alternative-task");

    // then
    assertThat(migrationStageRecords(processInstanceKey))
        .extracting(
            Record::getIntent, r -> r.getValue().getElementId(), r -> r.getValue().getState())
        .containsExactly(tuple(CaseStageIntent.MIGRATED, "alternative", CaseStageState.ACTIVE));
  }

  @Test
  public void shouldDeleteAndRecreateStageWhenMigratingAwayAndBack() {
    // given
    final var sourceId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var sourceProcess =
        Bpmn.createExecutableProcess(sourceId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(sourceId))
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage stage-a")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final var targetProcess =
        Bpmn.createExecutableProcess(targetId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .serviceTask("task", task -> task.zeebeJobType(targetId))
            .subProcess(
                "stage-b",
                stage ->
                    stage
                        .name("Stage stage-b")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent())
            .endEvent()
            .done();
    final long sourceKey = deployAndGetKey(sourceProcess, sourceId);
    final long targetKey = deployAndGetKey(targetProcess, targetId);
    final long processInstanceKey = createCaseInstance(sourceId);

    // when
    migrate(processInstanceKey, targetKey);
    migrate(processInstanceKey, sourceKey);

    // then
    final var secondMigration =
        RecordingExporter.processInstanceMigrationRecords(ProcessInstanceMigrationIntent.MIGRATED)
            .withProcessInstanceKey(processInstanceKey)
            .skip(1)
            .getFirst();
    final var stageAIntents =
        RecordingExporter.records()
            .limit(record -> record.getPosition() == secondMigration.getPosition())
            .filter(record -> record.getValueType() == ValueType.CASE_STAGE)
            .filter(
                record -> {
                  final var stage = (CaseStageRecordValue) record.getValue();
                  return stage.getProcessInstanceKey() == processInstanceKey
                      && "stage-a".equals(stage.getElementId());
                })
            .map(Record::getIntent)
            .toList();
    assertThat(stageAIntents).endsWith(CaseStageIntent.DELETED, CaseStageIntent.CREATED);
  }

  private static void migrateMapped(
      final long processInstanceKey, final long targetKey, final String... sourceTargetPairs) {
    final var migration =
        ENGINE
            .processInstance()
            .withInstanceKey(processInstanceKey)
            .migration()
            .withTargetProcessDefinitionKey(targetKey);
    for (int i = 0; i < sourceTargetPairs.length; i += 2) {
      migration.addMappingInstruction(sourceTargetPairs[i], sourceTargetPairs[i + 1]);
    }
    migration.migrate();
  }

  private static long awaitJobKey(final long processInstanceKey, final String type) {
    return RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withType(type)
        .getFirst()
        .getKey();
  }

  private static CaseStageRecordValue awaitStage(
      final long processInstanceKey, final CaseStageIntent intent) {
    return RecordingExporter.caseStageRecords(intent)
        .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
        .getFirst()
        .getValue();
  }

  /**
   * The case and stage events of the migration step of the process instance, in the order they are
   * written, up to and including the end of the migration.
   */
  private static List<Record<?>> migrationEvents(final long processInstanceKey) {
    final var migrated =
        RecordingExporter.processInstanceMigrationRecords(ProcessInstanceMigrationIntent.MIGRATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    return RecordingExporter.records()
        .limit(record -> record.getPosition() == migrated.getPosition())
        .filter(record -> record.getSourceRecordPosition() == migrated.getSourceRecordPosition())
        .filter(
            record ->
                record.getValueType() == ValueType.CASE
                    || record.getValueType() == ValueType.CASE_STAGE
                    || record.getValueType() == ValueType.PROCESS_INSTANCE_MIGRATION)
        .<Record<?>>map(record -> record)
        .toList();
  }

  @SuppressWarnings("unchecked")
  private static List<Record<CaseStageRecordValue>> migrationStageRecords(
      final long processInstanceKey) {
    return migrationEvents(processInstanceKey).stream()
        .filter(record -> record.getValueType() == ValueType.CASE_STAGE)
        .map(record -> (Record<CaseStageRecordValue>) record)
        .toList();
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
