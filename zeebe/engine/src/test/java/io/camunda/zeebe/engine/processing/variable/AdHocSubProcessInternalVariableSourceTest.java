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
import io.camunda.zeebe.model.bpmn.builder.AdHocSubProcessBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceMigrationRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.function.Consumer;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that an ad-hoc sub-process writes itself: its metadata, the
 * output element of each inner instance and its output collection. The causing element is always
 * the ad-hoc sub-process instance.
 */
public final class AdHocSubProcessInternalVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String AD_HOC_SUB_PROCESS_ID = "ad-hoc";
  private static final String TARGET_AD_HOC_SUB_PROCESS_ID = "ad-hoc-target";
  private static final String METADATA_VARIABLE = "adHocSubProcessElements";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceMetadataFromAdHocSubProcessAtActivation() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(ahsp -> ahsp.serviceTask("A", t -> t.zeebeJobType(jobType)), false))
        .deploy();

    // when
    final long processInstanceKey = createInstance(List.of("A"));

    // then
    final long adHocSubProcessKey = adHocSubProcessKey(processInstanceKey);
    final var metadata =
        RecordingExporter.variableRecords(VariableIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withName(METADATA_VARIABLE)
            .getFirst();
    assertThat(metadata.getValue().getScopeKey()).isEqualTo(adHocSubProcessKey);
    assertThat(sourceOf(metadata))
        .isEqualTo(
            tuple(
                VariableOperationType.AD_HOC_SUB_PROCESS_METADATA,
                adHocSubProcessKey,
                AD_HOC_SUB_PROCESS_ID,
                -1));
  }

  @Test
  public void shouldSourceOutputElementFromAdHocSubProcess() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                ahsp -> {
                  ahsp.serviceTask("A", t -> t.zeebeJobType(jobType));
                  ahsp.serviceTask("B", t -> t.zeebeJobType(jobType));
                },
                true))
        .deploy();

    // when
    final long processInstanceKey = createInstance(List.of("A", "B"));

    // then
    final long adHocSubProcessKey = adHocSubProcessKey(processInstanceKey);
    final var innerInstanceKeys = innerInstanceKeys(processInstanceKey);
    final var outputElementSource =
        tuple(
            VariableOperationType.AD_HOC_SUB_PROCESS_OUTPUT_ELEMENT,
            adHocSubProcessKey,
            AD_HOC_SUB_PROCESS_ID,
            -1);
    assertThat(
            RecordingExporter.variableRecords(VariableIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .withName("result")
                .limit(2))
        .extracting(
            record -> record.getValue().getScopeKey(),
            record -> record.getValue().getValue(),
            AdHocSubProcessInternalVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(
            tuple(innerInstanceKeys.get(0), "null", outputElementSource),
            tuple(innerInstanceKeys.get(1), "null", outputElementSource));
  }

  @Test
  public void shouldSourceMetadataFromAdHocSubProcessAfterMigration() {
    // given
    final long targetDefinitionKey = deployProcessAndMigrationTarget();
    final long processInstanceKey = createInstance(List.of("A"));
    awaitJob(processInstanceKey);

    // when
    migrate(processInstanceKey, targetDefinitionKey);

    // then
    final long adHocSubProcessKey = adHocSubProcessKey(processInstanceKey);
    final var metadata =
        RecordingExporter.variableRecords(VariableIntent.UPDATED)
            .withProcessInstanceKey(processInstanceKey)
            .withName(METADATA_VARIABLE)
            .getFirst();
    assertThat(metadata.getValue().getScopeKey()).isEqualTo(adHocSubProcessKey);
    assertThat(sourceOf(metadata))
        .isEqualTo(
            tuple(
                VariableOperationType.AD_HOC_SUB_PROCESS_METADATA,
                adHocSubProcessKey,
                TARGET_AD_HOC_SUB_PROCESS_ID,
                -1));
  }

  @Test
  public void shouldNotSourceMigratedVariablesFromMetadataUpdate() {
    // given
    final long targetDefinitionKey = deployProcessAndMigrationTarget();
    final long processInstanceKey = createInstance(List.of("A"));
    awaitJob(processInstanceKey);

    // when
    // the migration reuses one variable record, and the inner instance is migrated after the
    // ad-hoc sub-process rewrote its metadata, so its variables must not inherit that source
    final var migrated = migrate(processInstanceKey, targetDefinitionKey);

    // then
    final var migratedVariables =
        RecordingExporter.records()
            .between(0L, migrated.getPosition())
            .variableRecords()
            .withIntent(VariableIntent.MIGRATED)
            .withProcessInstanceKey(processInstanceKey)
            .toList();
    assertThat(migratedVariables)
        .extracting(record -> record.getValue().getName())
        .contains("result");
    assertThat(migratedVariables)
        .extracting(record -> record.getValue().getSource().getType())
        .containsOnly(VariableOperationType.UNKNOWN);
  }

  private BpmnModelInstance process(
      final Consumer<AdHocSubProcessBuilder> elements, final boolean withOutputCollection) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .adHocSubProcess(
            AD_HOC_SUB_PROCESS_ID,
            ahsp -> {
              ahsp.zeebeActiveElementsCollectionExpression("activateElements");
              if (withOutputCollection) {
                ahsp.zeebeOutputCollection("results").zeebeOutputElementExpression("result");
              }
              elements.accept(ahsp);
            })
        .endEvent()
        .done();
  }

  /** Deploys the process under test and a target with another ad-hoc sub-process id. */
  private long deployProcessAndMigrationTarget() {
    final String targetProcessId = Strings.newRandomValidBpmnId();
    final var deployment =
        ENGINE
            .deployment()
            .withXmlResource(
                process(ahsp -> ahsp.serviceTask("A", t -> t.zeebeJobType(jobType)), true))
            .withXmlResource(
                Bpmn.createExecutableProcess(targetProcessId)
                    .startEvent()
                    .adHocSubProcess(
                        TARGET_AD_HOC_SUB_PROCESS_ID,
                        ahsp ->
                            ahsp.zeebeOutputCollection("results")
                                .zeebeOutputElementExpression("result")
                                .serviceTask("B", t -> t.zeebeJobType(jobType)))
                    .endEvent()
                    .done())
            .deploy();
    return deployment.getValue().getProcessesMetadata().stream()
        .filter(process -> process.getBpmnProcessId().equals(targetProcessId))
        .findFirst()
        .orElseThrow()
        .getProcessDefinitionKey();
  }

  /** Waits until the job of the inner instance exists, so the inner instance is active. */
  private void awaitJob(final long processInstanceKey) {
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withType(jobType)
        .await();
  }

  private Record<ProcessInstanceMigrationRecordValue> migrate(
      final long processInstanceKey, final long targetDefinitionKey) {
    return ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .migration()
        .withTargetProcessDefinitionKey(targetDefinitionKey)
        .addMappingInstruction(AD_HOC_SUB_PROCESS_ID, TARGET_AD_HOC_SUB_PROCESS_ID)
        .addMappingInstruction("A", "B")
        .migrate();
  }

  private long createInstance(final List<String> elementsToActivate) {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable("activateElements", elementsToActivate)
        .create();
  }

  private static long adHocSubProcessKey(final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.AD_HOC_SUB_PROCESS)
        .getFirst()
        .getKey();
  }

  private static List<Long> innerInstanceKeys(final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.AD_HOC_SUB_PROCESS_INNER_INSTANCE)
        .limit(2)
        .map(Record::getKey)
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(
        source.getType(),
        source.getElementInstanceKey(),
        source.getElementId(),
        source.getItemIndex());
  }
}
