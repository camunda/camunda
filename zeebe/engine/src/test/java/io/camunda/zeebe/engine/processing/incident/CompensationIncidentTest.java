/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ServiceTaskBuilder;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CompensationSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class CompensationIncidentTest {

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withEngineConfig(
              config ->
                  config.setMaxElementActivationCountByType(
                      Map.of(BpmnElementType.BOUNDARY_EVENT, 1)));

  private static final String PROCESS_ID = "compensation-process";
  private static final String COMPENSATION_HANDLER_ID = "Undo-A";
  private static final String COMPENSATION_HANDLER_JOB_TYPE = "Undo-A";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private BpmnModelInstance processWithCompensation(
      final Consumer<ServiceTaskBuilder> elementModifier) {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .manualTask("A")
        .boundaryEvent()
        .compensation(
            compensation -> {
              final var serviceTask =
                  compensation
                      .serviceTask(COMPENSATION_HANDLER_ID)
                      .zeebeJobType(COMPENSATION_HANDLER_JOB_TYPE);
              elementModifier.accept(serviceTask);
            })
        .moveToActivity("A")
        .endEvent()
        .compensateEventDefinition()
        .done();
  }

  @Test
  public void shouldCreateIncidentForCompensationHandler() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(processWithCompensation(compensationHandler -> {}))
        .deploy();

    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(COMPENSATION_HANDLER_JOB_TYPE).fail();

    // then
    final var compensationHandlerActivated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(COMPENSATION_HANDLER_ID)
            .getFirst();

    final var jobCreated =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    final var incidentCreated =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    Assertions.assertThat(incidentCreated.getValue())
        .hasErrorType(ErrorType.JOB_NO_RETRIES)
        .hasErrorMessage("No more retries left.")
        .hasElementId(COMPENSATION_HANDLER_ID)
        .hasElementInstanceKey(compensationHandlerActivated.getKey())
        .hasVariableScopeKey(compensationHandlerActivated.getKey())
        .hasJobKey(jobCreated.getKey())
        .hasProcessInstanceKey(processInstanceKey)
        .hasProcessDefinitionKey(compensationHandlerActivated.getValue().getProcessDefinitionKey())
        .hasBpmnProcessId(PROCESS_ID)
        .hasTenantId(compensationHandlerActivated.getValue().getTenantId());
  }

  @Test
  public void shouldCreateIncidentIfCompensationHandlerFails() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(processWithCompensation(compensationHandler -> {}))
        .deploy();

    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(COMPENSATION_HANDLER_JOB_TYPE).fail();

    // then
    ENGINE
        .job()
        .ofInstance(processInstanceKey)
        .withType(COMPENSATION_HANDLER_JOB_TYPE)
        .withRetries(1)
        .updateRetries();
    ENGINE.incident().ofInstance(processInstanceKey).resolve();
    ENGINE.job().ofInstance(processInstanceKey).withType(COMPENSATION_HANDLER_JOB_TYPE).complete();

    assertThat(RecordingExporter.records().limitToProcessInstance(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsSubsequence(
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.TRIGGERED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(ValueType.JOB, JobIntent.FAILED),
            tuple(ValueType.INCIDENT, IncidentIntent.CREATED),
            tuple(ValueType.INCIDENT, IncidentIntent.RESOLVED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.COMPLETED));
  }

  @Test
  public void shouldDeferCompensationUntilItsBoundaryLoopIncidentIsResolved() {
    // given
    final var processId = "compensation-boundary-loop";
    final var boundaryId = "compensation-loop-boundary";
    final var work = "compensable-work";
    final var undo = "undo-compensable-work";
    final var process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .subProcess("repeat")
            .multiInstance(m -> m.zeebeInputCollectionExpression("[1,2]"))
            .embeddedSubProcess()
            .startEvent()
            .serviceTask(
                work,
                task ->
                    task.zeebeJobType(work)
                        .boundaryEvent(boundaryId)
                        .compensation(handler -> handler.serviceTask(undo).zeebeJobType(undo)))
            .endEvent()
            .subProcessDone()
            .endEvent("compensate")
            .compensateEventDefinition()
            .done();
    ENGINE.deployment().withXmlResource(process).deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    for (final var job :
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(work)
            .limit(2)
            .toList()) {
      ENGINE.job().withKey(job.getKey()).complete();
    }
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(boundaryId)
            .getFirst();
    final var firstHandler =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(undo)
            .getFirst();
    ENGINE.job().withKey(firstHandler.getKey()).complete();

    // An independent termination would strand the waiting compensation throw.
    final var rejection =
        ENGINE
            .processInstance()
            .withInstanceKey(processInstanceKey)
            .modification()
            .terminateElement(incident.getValue().getElementInstanceKey())
            .expectRejection()
            .modify();
    assertThat(rejection.getRejectionReason()).contains("Cannot terminate compensation boundary");

    // when
    ENGINE.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    final var secondHandler =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(undo)
            .skip(1)
            .getFirst();
    ENGINE.job().withKey(secondHandler.getKey()).complete();

    // then
    final var resolved =
        RecordingExporter.incidentRecords(IncidentIntent.RESOLVED)
            .withRecordKey(incident.getKey())
            .getFirst();
    final var completed =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withRecordKey(processInstanceKey)
            .getFirst();
    assertThat(secondHandler.getPosition())
        .isBetween(resolved.getPosition(), completed.getPosition());
    final var deferred =
        RecordingExporter.compensationSubscriptionRecords()
            .withIntent(CompensationSubscriptionIntent.TRIGGER_DEFERRED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(
            RecordingExporter.compensationSubscriptionRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withRecordKey(deferred.getKey())
                .limit(4))
        .extracting(Record::getIntent)
        .containsExactly(
            CompensationSubscriptionIntent.CREATED,
            CompensationSubscriptionIntent.TRIGGER_DEFERRED,
            CompensationSubscriptionIntent.TRIGGERED,
            CompensationSubscriptionIntent.COMPLETED);
    assertThat(
            RecordingExporter.compensationSubscriptionRecords()
                .withIntent(CompensationSubscriptionIntent.TRIGGERED)
                .withRecordKey(deferred.getKey())
                .getFirst()
                .getPosition())
        .isGreaterThan(resolved.getPosition());
  }

  @Test
  public void shouldRejectTerminatingThrowWaitingForPausedCompensationBoundary() {
    // given
    final var processInstanceKey = startPausedCompensationWithParallelBranch("throw-paused");
    final var throwKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("throw")
            .getFirst()
            .getKey();

    // when: the parallel branch would keep the scope, and the paused boundary, alive
    final var rejection =
        ENGINE
            .processInstance()
            .withInstanceKey(processInstanceKey)
            .modification()
            .terminateElement(throwKey)
            .expectRejection()
            .modify();

    // then
    assertThat(rejection.getRejectionReason())
        .contains("Cannot terminate compensation throw event instance");
  }

  @Test
  public void shouldTerminatePausedCompensationBoundaryTogetherWithItsEnclosingScope() {
    // given
    final var processInstanceKey = startPausedCompensationWithParallelBranch("scope-terminated");
    final var outerKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("outer")
            .getFirst()
            .getKey();
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("paused-boundary")
            .getFirst();
    final var deferred =
        RecordingExporter.compensationSubscriptionRecords()
            .withIntent(CompensationSubscriptionIntent.TRIGGER_DEFERRED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElement(incident.getValue().getElementInstanceKey())
        .terminateElement(outerKey)
        .modify();

    // then
    assertThat(
            RecordingExporter.incidentRecords(IncidentIntent.RESOLVED)
                .withRecordKey(incident.getKey())
                .exists())
        .isTrue();
    final var terminated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
            .withRecordKey(outerKey)
            .getFirst();
    final var deleted =
        RecordingExporter.compensationSubscriptionRecords()
            .withIntent(CompensationSubscriptionIntent.DELETED)
            .withRecordKey(deferred.getKey())
            .getFirst();
    assertThat(deleted.getPosition()).isLessThan(terminated.getPosition());
  }

  /** Starts a compensation whose second boundary is paused while a parallel branch keeps going. */
  private long startPausedCompensationWithParallelBranch(final String processId) {
    final var work = processId + "-work";
    final var undo = processId + "-undo";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .parallelGateway("fork")
                .subProcess("outer")
                .embeddedSubProcess()
                .startEvent()
                .subProcess("repeat")
                .multiInstance(m -> m.zeebeInputCollectionExpression("[1,2]"))
                .embeddedSubProcess()
                .startEvent()
                .serviceTask(
                    "work",
                    task ->
                        task.zeebeJobType(work)
                            .boundaryEvent("paused-boundary")
                            .compensation(handler -> handler.serviceTask(undo).zeebeJobType(undo)))
                .endEvent()
                .subProcessDone()
                .intermediateThrowEvent("throw")
                .compensateEventDefinition()
                .compensateEventDefinitionDone()
                .endEvent()
                .subProcessDone()
                .endEvent()
                .moveToNode("fork")
                .serviceTask("keep", task -> task.zeebeJobType(processId + "-keep"))
                .endEvent()
                .done())
        .deploy();
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    for (final var job :
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(work)
            .limit(2)
            .toList()) {
      ENGINE.job().withKey(job.getKey()).complete();
    }
    RecordingExporter.incidentRecords(IncidentIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId("paused-boundary")
        .getFirst();
    return processInstanceKey;
  }

  @Test
  public void shouldCreateIncidentIfInputMappingsFail() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            processWithCompensation(
                compensationHandler ->
                    compensationHandler.zeebeInputExpression("assert(x, x != null)", "not_null")))
        .deploy();

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // then
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Map.of("x", "1")).update();
    ENGINE.incident().ofInstance(processInstanceKey).resolve();
    ENGINE.job().ofInstance(processInstanceKey).withType(COMPENSATION_HANDLER_JOB_TYPE).complete();

    assertThat(RecordingExporter.records().limitToProcessInstance(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsSubsequence(
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.TRIGGERED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_ACTIVATING),
            tuple(ValueType.INCIDENT, IncidentIntent.CREATED),
            tuple(ValueType.INCIDENT, IncidentIntent.RESOLVED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.COMPLETED));
  }

  @Test
  public void shouldCreateIncidentIfOutputMappingsFail() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            processWithCompensation(
                compensationHandler ->
                    compensationHandler.zeebeOutputExpression("assert(x, x != null)", "not_null")))
        .deploy();

    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(COMPENSATION_HANDLER_JOB_TYPE).complete();

    // then
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Map.of("x", "1")).update();
    ENGINE.incident().ofInstance(processInstanceKey).resolve();

    assertThat(RecordingExporter.records().limitToProcessInstance(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsSubsequence(
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.TRIGGERED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(ValueType.INCIDENT, IncidentIntent.CREATED),
            tuple(ValueType.INCIDENT, IncidentIntent.RESOLVED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.COMPLETED));
  }

  @Test
  public void shouldResolveIncidentIfCompensationHandlerTerminates() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(processWithCompensation(compensationHandler -> {}))
        .deploy();

    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    ENGINE.job().ofInstance(processInstanceKey).withType(COMPENSATION_HANDLER_JOB_TYPE).fail();

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertThat(RecordingExporter.records().limitToProcessInstance(processInstanceKey))
        .extracting(Record::getValueType, Record::getIntent)
        .containsSubsequence(
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.TRIGGERED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(ValueType.INCIDENT, IncidentIntent.CREATED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.CANCEL),
            tuple(ValueType.COMPENSATION_SUBSCRIPTION, CompensationSubscriptionIntent.DELETED),
            tuple(ValueType.INCIDENT, IncidentIntent.RESOLVED),
            tuple(ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_TERMINATED));
  }
}
