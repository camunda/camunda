/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.CREATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATING;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_COMPLETED;
import static io.camunda.zeebe.protocol.record.value.ErrorType.EXECUTION_LIMIT_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import io.camunda.zeebe.protocol.record.intent.SignalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class ExecutionLimitEventTriggerTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();
  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldCompleteBlockedBoundaryEventAfterResolveWithoutActivatingItAgain() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var boundaryId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("wait", task -> task.zeebeJobType(processId))
                .boundaryEvent(boundaryId)
                .signal(signalName)
                .cancelActivity(false)
                .zeebeMaxActivations(1)
                .endEvent()
                .done())
        .deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.signalSubscriptionRecords(SignalSubscriptionIntent.CREATED)
        .withSignalName(signalName)
        .await();
    ENGINE.signal().withSignalName(signalName).broadcast();
    RecordingExporter.processInstanceRecords(ELEMENT_COMPLETED)
        .withProcessInstanceKey(instance)
        .withElementId(boundaryId)
        .await();

    // when
    ENGINE.signal().withSignalName(signalName).broadcast();
    final var activation =
        RecordingExporter.processInstanceRecords(ELEMENT_ACTIVATING)
            .withProcessInstanceKey(instance)
            .withElementId(boundaryId)
            .skip(1)
            .getFirst();
    final long boundaryKey = activation.getKey();
    final var outcome =
        RecordingExporter.records()
            .filter(
                record ->
                    (record.getIntent() == CREATED
                            && record.getValue() instanceof final IncidentRecordValue incident
                            && incident.getElementInstanceKey() == boundaryKey)
                        || (record.getIntent() == ELEMENT_COMPLETED
                            && record.getKey() == boundaryKey
                            && record.getValue() instanceof ProcessInstanceRecordValue))
            .getFirst();

    // then
    assertThat(outcome.getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident -> assertThat(incident.getErrorType()).isEqualTo(EXECUTION_LIMIT_EXCEEDED));
    ENGINE.incident().ofInstance(instance).withKey(outcome.getKey()).resolve();
    final var completed =
        RecordingExporter.processInstanceRecords(ELEMENT_COMPLETED)
            .withRecordKey(boundaryKey)
            .getFirst();
    assertThat(
            RecordingExporter.processInstanceRecords()
                .limit(record -> record.getPosition() >= completed.getPosition())
                .withRecordKey(boundaryKey)
                .withIntent(ELEMENT_ACTIVATING))
        .hasSize(1);
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  @Test
  public void shouldApplyExecutionLimitToEventSubprocess() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    final var subprocessId = Strings.newRandomValidBpmnId();
    final var model = Bpmn.createExecutableProcess(processId);
    model.startEvent().serviceTask("wait", task -> task.zeebeJobType(processId)).endEvent();
    model.eventSubProcess(
        subprocessId,
        subprocess ->
            subprocess
                .addExtensionElement(
                    ZeebeExecutionLimitDefinition.class, limit -> limit.setMaxActivations("1"))
                .startEvent()
                .interrupting(false)
                .signal(signalName)
                .endEvent());
    ENGINE.deployment().withXmlResource(model.done()).deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    RecordingExporter.signalSubscriptionRecords(SignalSubscriptionIntent.CREATED)
        .withSignalName(signalName)
        .await();
    ENGINE.signal().withSignalName(signalName).broadcast();
    RecordingExporter.processInstanceRecords(ELEMENT_COMPLETED)
        .withProcessInstanceKey(instance)
        .withElementId(subprocessId)
        .await();

    // when
    ENGINE.signal().withSignalName(signalName).broadcast();

    // then
    final var incident =
        RecordingExporter.incidentRecords(CREATED)
            .withProcessInstanceKey(instance)
            .withElementId(subprocessId)
            .getFirst();
    assertThat(incident.getValue().getErrorType()).isEqualTo(EXECUTION_LIMIT_EXCEEDED);
    ENGINE.incident().ofInstance(instance).withKey(incident.getKey()).resolve();
    RecordingExporter.processInstanceRecords(ELEMENT_COMPLETED)
        .withRecordKey(incident.getValue().getElementInstanceKey())
        .await();
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }
}
