/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.compensation;

import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATING;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_COMPLETED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_TERMINATED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CompensationSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class ExecutionLimitCompensationTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();
  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldWaitForBlockedCompensationBoundaryAndStartItsHandlerOnceAfterResolution() {
    // given
    final var handlerType = Strings.newRandomValidBpmnId();
    final long instance = triggerTwoCompensations(handlerType);
    final var firstHandler =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withType(handlerType)
            .getFirst();
    final var secondBoundary =
        RecordingExporter.processInstanceRecords(ELEMENT_ACTIVATING)
            .withProcessInstanceKey(instance)
            .withElementId("compensate")
            .skip(1)
            .getFirst();
    final var outcome =
        RecordingExporter.records()
            .filter(
                record ->
                    (record.getIntent() == IncidentIntent.CREATED
                            && record.getValue() instanceof final IncidentRecordValue incident
                            && incident.getElementInstanceKey() == secondBoundary.getKey())
                        || (record.getIntent() == ELEMENT_COMPLETED
                            && record.getKey() == secondBoundary.getKey()))
            .getFirst();

    assertThat(outcome.getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident ->
                assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED));
    ENGINE.job().withKey(firstHandler.getKey()).complete();
    ENGINE.stop();
    ENGINE.start();

    // when
    final var resolved = ENGINE.incident().ofInstance(instance).withKey(outcome.getKey()).resolve();

    // then
    final var secondHandler =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withType(handlerType)
            .filter(record -> record.getPosition() > resolved.getPosition())
            .getFirst();
    assertThat(secondHandler.getPosition()).isGreaterThan(resolved.getPosition());
    final var handlerCompletion = ENGINE.job().withKey(secondHandler.getKey()).complete();
    final var throwCompletion =
        RecordingExporter.processInstanceRecords(ELEMENT_COMPLETED)
            .withProcessInstanceKey(instance)
            .withElementId("throw")
            .getFirst();
    assertThat(throwCompletion.getPosition()).isGreaterThan(handlerCompletion.getPosition());
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(instance)
                .jobRecords()
                .withIntent(JobIntent.CREATED)
                .withType(handlerType)
                .filter(record -> record.getPosition() > resolved.getPosition())
                .map(Record::getKey))
        .containsExactly(secondHandler.getKey());
  }

  @Test
  public void shouldDeleteBlockedSubscriptionWhenProcessIsCanceled() {
    // given
    final var handlerType = Strings.newRandomValidBpmnId();
    final long instance = triggerTwoCompensations(handlerType);
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
            .getFirst();
    final var subscription =
        RecordingExporter.compensationSubscriptionRecords()
            .withProcessInstanceKey(instance)
            .withIntent(CompensationSubscriptionIntent.TRIGGERED)
            .filter(record -> record.getValue().getCompensationHandlerInstanceKey() < 0)
            .getFirst();

    // when
    ENGINE.processInstance().withInstanceKey(instance).cancel();

    // then
    final var terminated =
        RecordingExporter.processInstanceRecords(ELEMENT_TERMINATED)
            .withRecordKey(instance)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() >= terminated.getPosition())
                .filter(
                    record ->
                        record.getValueType() == ValueType.COMPENSATION_SUBSCRIPTION
                            && record.getKey() == subscription.getKey())
                .map(Record::getIntent))
        .containsExactly(
            CompensationSubscriptionIntent.CREATED,
            CompensationSubscriptionIntent.TRIGGERED,
            CompensationSubscriptionIntent.DELETED);
    RecordingExporter.incidentRecords(IncidentIntent.RESOLVED)
        .withRecordKey(incident.getKey())
        .await();
  }

  @Test
  public void shouldFinishThrowWhenModificationSkipsItsBlockedBoundary() {
    // given
    final var handlerType = Strings.newRandomValidBpmnId();
    final long instance = triggerTwoCompensations(handlerType);
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
            .getFirst();
    ENGINE.job().ofInstance(instance).withType(handlerType).complete();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(instance)
        .modification()
        .terminateElement(incident.getValue().getElementInstanceKey())
        .modify();

    // then
    RecordingExporter.incidentRecords(IncidentIntent.RESOLVED)
        .withRecordKey(incident.getKey())
        .await();
    RecordingExporter.processInstanceRecords(ELEMENT_COMPLETED)
        .withProcessInstanceKey(instance)
        .withElementId("throw")
        .await();
  }

  @Test
  public void shouldTerminateBlockedBoundaryWhenModificationTerminatesItsThrow() {
    // given
    final var handlerType = Strings.newRandomValidBpmnId();
    final long instance = triggerTwoCompensations(handlerType);
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
            .getFirst();
    ENGINE.job().ofInstance(instance).withType(handlerType).complete();
    final var throwEvent =
        RecordingExporter.processInstanceRecords(ELEMENT_ACTIVATED)
            .withProcessInstanceKey(instance)
            .withElementId("throw")
            .getFirst();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(instance)
        .modification()
        .terminateElement(throwEvent.getKey())
        .modify();

    // then
    RecordingExporter.incidentRecords(IncidentIntent.RESOLVED)
        .withRecordKey(incident.getKey())
        .await();
    RecordingExporter.processInstanceRecords(ELEMENT_TERMINATED)
        .withRecordKey(incident.getValue().getElementInstanceKey())
        .await();
  }

  private static long triggerTwoCompensations(final String handlerType) {
    final var processId = Strings.newRandomValidBpmnId();
    final var process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask(
                "work",
                task ->
                    task.zeebeJobType(processId)
                        .boundaryEvent("compensate")
                        .zeebeMaxActivations(1)
                        .compensation(undo -> undo.serviceTask("undo").zeebeJobType(handlerType)))
            .exclusiveGateway("loop")
            .defaultFlow()
            .connectTo("work")
            .moveToNode("loop")
            .conditionExpression("repeat = false")
            .intermediateThrowEvent(
                "throw", event -> event.compensateEventDefinition().activityRef("work"))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(process).deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    ENGINE.job().ofInstance(instance).withType(processId).withVariable("repeat", true).complete();
    final var secondJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withType(processId)
            .skip(1)
            .getFirst();
    ENGINE.job().withKey(secondJob.getKey()).withVariable("repeat", false).complete();
    return instance;
  }
}
