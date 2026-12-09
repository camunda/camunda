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
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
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

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(
        source.getType(),
        source.getElementInstanceKey(),
        source.getElementId(),
        source.getItemIndex());
  }
}
