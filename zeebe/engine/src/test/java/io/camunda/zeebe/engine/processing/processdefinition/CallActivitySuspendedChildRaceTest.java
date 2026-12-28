/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.deployment.ProcessMetadataValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.Rule;
import org.junit.Test;

/**
 * Reproduces a race between a call activity creating its child instance and the suspension of the
 * child's process definition. The call activity checks the child definition when it is activated;
 * the child's ACTIVATE_ELEMENT is a follow-up command. A batch limit of {@value #BATCH_LIMIT} lets
 * the call activity activate within the batch of the parent's creation, while the child's
 * ACTIVATE_ELEMENT spills behind a suspension that is already on the log.
 */
public class CallActivitySuspendedChildRaceTest {

  private static final int BATCH_LIMIT = 5;

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule
  public final EngineRule engine = EngineRule.singlePartition().maxCommandsInBatch(BATCH_LIMIT);

  @Test
  public void shouldRunChildAcceptedByCallActivityBeforeItsDefinitionIsSuspended() {
    // given
    final var childProcessId = helper.getBpmnProcessId();
    final var parentProcessId = childProcessId + "_parent";
    final var jobType = helper.getJobType();
    final var child =
        deploy(
            Bpmn.createExecutableProcess(childProcessId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    final var parent =
        deploy(
            Bpmn.createExecutableProcess(parentProcessId)
                .startEvent()
                .callActivity("call", c -> c.zeebeProcessId(childProcessId))
                .endEvent()
                .done());

    // when - a create and a suspend of the child are on the log back to back, so the child's
    // ACTIVATE_ELEMENT is processed after the suspension
    engine.writeRecords(
        RecordToWrite.command()
            .processInstanceCreation(
                ProcessInstanceCreationIntent.CREATE,
                new ProcessInstanceCreationRecord()
                    .setProcessDefinitionKey(parent.getProcessDefinitionKey())),
        RecordToWrite.command()
            .key(-1L)
            .processDefinitionSuspension(
                ProcessDefinitionSuspensionIntent.SUSPEND,
                new ProcessDefinitionSuspensionRecord()
                    .setProcessDefinitionKey(child.getProcessDefinitionKey())));

    // then - the call activity accepted the child, so the child runs
    final var callActivityActivated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withBpmnProcessId(parentProcessId)
            .withElementType(BpmnElementType.CALL_ACTIVITY)
            .getFirst();
    final long parentKey = callActivityActivated.getValue().getProcessInstanceKey();

    final var childActivated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withParentProcessInstanceKey(parentKey)
            .withElementType(BpmnElementType.PROCESS)
            .limit(1)
            .exists();
    assertThat(childActivated)
        .describedAs("a child accepted by the call activity before the suspend is activated")
        .isTrue();

    final var suspended =
        RecordingExporter.processDefinitionSuspensionRecords(
                ProcessDefinitionSuspensionIntent.SUSPENDED)
            .withProcessDefinitionKey(child.getProcessDefinitionKey())
            .getFirst();
    final var childActivating =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withParentProcessInstanceKey(parentKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(callActivityActivated.getPosition())
        .describedAs("the call activity was activated before the suspension took effect")
        .isLessThan(suspended.getPosition());
    assertThat(childActivating.getPosition())
        .describedAs("the child is activated after the suspension was applied")
        .isGreaterThan(suspended.getPosition());

    // when
    engine
        .job()
        .ofInstance(childActivating.getValue().getProcessInstanceKey())
        .withType(jobType)
        .complete();

    // then
    final var parentCompleted =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withProcessInstanceKey(parentKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(parentCompleted)
        .describedAs("the parent completes after the child completed")
        .isNotNull();
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() >= parentCompleted.getPosition())
                .incidentRecords()
                .withProcessInstanceKey(parentKey)
                .filter(r -> r.getValue().getErrorType() == ErrorType.CALLED_ELEMENT_ERROR)
                .exists())
        .describedAs("the call activity raised no incident")
        .isFalse();
  }

  private ProcessMetadataValue deploy(final BpmnModelInstance model) {
    return engine
        .deployment()
        .withXmlResource(model)
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst();
  }
}
