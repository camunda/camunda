/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.activity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.JobKind;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Runs with a process depth limit that the root process already reaches, in its own class because
 * the engine configuration is shared by all tests of a class.
 */
public final class CallActivityStubDepthTest {

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition().withEngineConfig(config -> config.setMaxProcessDepth(1));

  private static final String CALL_ACTIVITY_ID = "call";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldParkStubJobAtTheDepthLimit() {
    // given a call activity at the depth limit that calls a listed process
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId));

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(calledId)
            .create();

    // then
    assertThat(
            RecordingExporter.jobRecords(JobIntent.CREATED)
                .withJobKind(JobKind.CALL_ACTIVITY_STUB)
                .valueFilter(job -> job.getRootProcessInstanceKey() == processInstanceKey)
                .exists())
        .describedAs("Expected a stub job, as no child instance is created")
        .isTrue();
  }

  @Test
  public void shouldRaiseIncidentAtTheDepthLimitWhenProcessIsNotListed() {
    // given a call activity at the depth limit that calls an unlisted process
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId));

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(parentId).create();

    // then
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst()
            .getValue();
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage()).contains("reached the maximum depth of 1");
  }

  @Test
  public void shouldRaiseIncidentAtTheDepthLimitWhenInstanceStubsOnlyAnotherBpmnProcessId() {
    // given a call activity at the depth limit that calls an unlisted process
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    deploy(parentCalling(parentId, calledId));

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(Strings.newRandomValidBpmnId())
            .create();

    // then
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst()
            .getValue();
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.CALLED_ELEMENT_ERROR);
    assertThat(incident.getErrorMessage()).contains("reached the maximum depth of 1");
  }

  @Test
  public void shouldRaiseIncidentBeforeStartExecutionListenerWithoutStubList() {
    // given a call activity with a start execution listener at the depth limit
    final var parentId = Strings.newRandomValidBpmnId();
    final var calledId = Strings.newRandomValidBpmnId();
    final var listenerType = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(parentId)
            .startEvent()
            .callActivity(
                CALL_ACTIVITY_ID,
                c -> c.zeebeProcessId(calledId).zeebeStartExecutionListener(listenerType))
            .endEvent()
            .done());

    // when
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(parentId).create();

    // then
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == incident.getPosition())
                .jobRecords()
                .withIntent(JobIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .withType(listenerType)
                .exists())
        .describedAs("Expected the depth incident before any start execution listener runs")
        .isFalse();
  }

  private static void deploy(final BpmnModelInstance model) {
    ENGINE.deployment().withXmlResource(Strings.newRandomValidBpmnId() + ".bpmn", model).deploy();
  }

  private static BpmnModelInstance parentCalling(
      final String processId, final String calledProcessId) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .callActivity(CALL_ACTIVITY_ID, c -> c.zeebeProcessId(calledProcessId))
        .endEvent()
        .done();
  }
}
