/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.engine.state.mutable.MutableIncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableJobState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
public final class IncidentStateTest {

  private MutableIncidentState incidentState;
  private MutableElementInstanceState elementInstanceState;
  private MutableJobState jobState;
  private MutableProcessingState processingState;

  @BeforeEach
  public void setUp() {
    elementInstanceState = processingState.getElementInstanceState();
    jobState = processingState.getJobState();
    incidentState = processingState.getIncidentState();
  }

  @Test
  void shouldTrackOpenLoopIncidentsAcrossResolutionAndMigration() {
    // given
    final var appliers = new EventAppliers().registerEventAppliers(processingState);
    final var first = createIncident(1235, ErrorType.EXECUTION_LIMIT_EXCEEDED, "Limit exceeded");
    final var second = createIncident(1236, ErrorType.EXECUTION_LIMIT_EXCEEDED, "Limit exceeded");
    final var routing =
        createIncident(1237, ErrorType.CONDITION_ERROR, "Expected to activate element 'process'");
    appliers.applyState(5_000, IncidentIntent.CREATED, routing, 3);
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "process")).isFalse();
    appliers.applyState(5_001, IncidentIntent.CREATED, first, 3);
    appliers.applyState(5_002, IncidentIntent.CREATED, second, 3);

    // when
    appliers.applyState(5_001, IncidentIntent.RESOLVED, first, 5);
    appliers.applyState(5_001, IncidentIntent.RESOLVED, first, 5);

    // then
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "process")).isTrue();

    // when
    final var migrated =
        incidentState.getIncidentRecord(5_002).setElementId(wrapString("migrated"));
    appliers.applyState(5_002, IncidentIntent.MIGRATED, migrated, 2);

    // then
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "process")).isFalse();
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "migrated")).isTrue();
    appliers.applyState(5_002, IncidentIntent.RESOLVED, migrated, 5);
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "migrated")).isFalse();
  }

  @Test
  void shouldNotIndexIncidentsOnLegacyReplay() {
    // given
    final var appliers = new EventAppliers().registerEventAppliers(processingState);
    final var incident = createIncident(1235, ErrorType.EXECUTION_LIMIT_EXCEEDED, "Limit exceeded");

    // when
    appliers.applyState(5_000, IncidentIntent.CREATED, incident, 2);
    incident.setElementId(wrapString("migrated"));
    appliers.applyState(5_000, IncidentIntent.MIGRATED, incident, 1);

    // then
    assertIncident(incident, incidentState.getIncidentRecord(5_000));
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "process")).isFalse();
    assertThat(incidentState.hasUnresolvedLoopDetectionIncident(4321, "migrated")).isFalse();
  }

  @Test
  void shouldKeepTheLastEmptyBodyBreachAfterIncidentResolution() {
    // given
    final var appliers = new EventAppliers().registerEventAppliers(processingState);
    final var incidentKey = 5_000L;
    final var processKey = 4321L;
    final var bodyKey = 1235L;
    final var elementId = wrapString("mi-task");
    elementInstanceState.createInstance(
        new ElementInstance(
            bodyKey,
            ProcessInstanceIntent.ELEMENT_ACTIVATING,
            new ProcessInstanceRecord()
                .setProcessInstanceKey(processKey)
                .setElementId(elementId)
                .setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY)));
    elementInstanceState.incrementMultiInstanceBodyActivationCounter(processKey, elementId);
    final var incident =
        new IncidentRecord()
            .setProcessInstanceKey(processKey)
            .setElementInstanceKey(bodyKey)
            .setElementId(elementId)
            .setErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
            .setErrorMessage("Limit exceeded");

    // when
    appliers.applyState(incidentKey, IncidentIntent.CREATED, incident, 3);
    elementInstanceState.incrementMultiInstanceBodyActivationCounter(processKey, elementId);
    appliers.applyState(incidentKey, IncidentIntent.RESOLVED, incident, 5);

    // then
    assertThat(elementInstanceState.getLastEmptyMultiInstanceBodyBreach(processKey, elementId))
        .isOne();
    assertThat(elementInstanceState.getMultiInstanceBodyActivationCounter(processKey, elementId))
        .isEqualTo(2);
  }

  private IncidentRecord createIncident(
      final long elementKey, final ErrorType errorType, final String message) {
    elementInstanceState.createInstance(
        new ElementInstance(
            elementKey, ProcessInstanceIntent.ELEMENT_ACTIVATING, new ProcessInstanceRecord()));
    return new IncidentRecord()
        .setProcessInstanceKey(4321)
        .setElementInstanceKey(elementKey)
        .setElementId(wrapString("process"))
        .setErrorType(errorType)
        .setErrorMessage(message);
  }

  @Test
  public void shouldCreateProcessIncident() {
    // given
    final IncidentRecord expectedRecord = createProcessInstanceIncident();

    // when
    incidentState.createIncident(5_000, expectedRecord);

    // then
    final IncidentRecord storedRecord = incidentState.getIncidentRecord(5_000);
    assertIncident(expectedRecord, storedRecord);
  }

  @Test
  public void shouldFindIncidentByElementInstanceKey() {
    // given
    final IncidentRecord expectedRecord = createProcessInstanceIncident();
    incidentState.createIncident(5_000, expectedRecord);

    // when
    final long processInstanceIncidentKey = incidentState.getProcessInstanceIncidentKey(1234);

    // then
    assertThat(processInstanceIncidentKey).isEqualTo(5_000);
    final IncidentRecord storedRecord = incidentState.getIncidentRecord(processInstanceIncidentKey);
    assertIncident(expectedRecord, storedRecord);
  }

  @Test
  public void shouldNotFindIncidentByElementInstanceKey() {
    // given
    final IncidentRecord expectedRecord = createJobIncident();
    incidentState.createIncident(5_000, expectedRecord);

    // when
    final long processInstanceIncidentKey = incidentState.getProcessInstanceIncidentKey(1234);

    // then
    assertThat(processInstanceIncidentKey).isEqualTo(IncidentState.MISSING_INCIDENT);
  }

  @Test
  public void shouldDeleteProcessInstanceIncident() {
    // given
    final IncidentRecord expectedRecord = createProcessInstanceIncident();
    incidentState.createIncident(5_000, expectedRecord);

    // when
    incidentState.deleteIncident(5_000);

    // then
    final IncidentRecord incidentRecord = incidentState.getIncidentRecord(5_000);
    assertThat(incidentRecord).isNull();

    final long processInstanceIncidentKey = incidentState.getProcessInstanceIncidentKey(1234);
    assertThat(processInstanceIncidentKey).isEqualTo(IncidentState.MISSING_INCIDENT);
  }

  @Test
  public void shouldCreateJobIncident() {
    // given
    final IncidentRecord expectedRecord = createJobIncident();

    // when
    incidentState.createIncident(5_000, expectedRecord);

    // then
    final IncidentRecord storedRecord = incidentState.getIncidentRecord(5_000);
    assertIncident(expectedRecord, storedRecord);
  }

  @Test
  public void shouldFindIncidentByJobKey() {
    // given
    final IncidentRecord expectedRecord = createJobIncident();
    incidentState.createIncident(5_000, expectedRecord);

    // when
    final long jobIncidentKey = incidentState.getJobIncidentKey(1234);

    // then
    assertThat(jobIncidentKey).isEqualTo(5_000);
    final IncidentRecord storedRecord = incidentState.getIncidentRecord(jobIncidentKey);
    assertIncident(expectedRecord, storedRecord);
  }

  @Test
  public void shouldNotFindIncidentByJobKey() {
    // given
    final IncidentRecord expectedRecord = createProcessInstanceIncident();
    incidentState.createIncident(5_000, expectedRecord);

    // when
    final long jobIncidentKey = incidentState.getJobIncidentKey(1234);

    // then
    assertThat(jobIncidentKey).isEqualTo(IncidentState.MISSING_INCIDENT);
  }

  @Test
  public void shouldDeleteJobIncident() {
    // given
    final IncidentRecord expectedRecord = createJobIncident();
    incidentState.createIncident(5_000, expectedRecord);

    // when
    incidentState.deleteIncident(5_000);

    // then
    final IncidentRecord incidentRecord = incidentState.getIncidentRecord(5_000);
    assertThat(incidentRecord).isNull();

    final long jobIncidentKey = incidentState.getJobIncidentKey(1234);
    assertThat(jobIncidentKey).isEqualTo(IncidentState.MISSING_INCIDENT);
  }

  @Test
  public void shouldNotOverwritePreviousRecord() {
    // given
    final long key = 1L;
    final IncidentRecord writtenRecord = createJobIncident();

    // when
    incidentState.createIncident(key, writtenRecord);
    writtenRecord.setJobKey(2048);

    // then
    final IncidentRecord readRecord = incidentState.getIncidentRecord(1L);
    assertThat(readRecord.getJobKey()).isNotEqualTo(writtenRecord.getJobKey()).isEqualTo(1234);
    assertThat(writtenRecord.getJobKey()).isEqualTo(2048);
  }

  public IncidentRecord createJobIncident() {
    jobState.create(1234, new JobRecord().setType("test"));

    final var expectedRecord = new IncidentRecord();
    expectedRecord.setJobKey(1234);
    expectedRecord.setErrorMessage("Error because of error");
    expectedRecord.setErrorType(ErrorType.EXTRACT_VALUE_ERROR);
    return expectedRecord;
  }

  public IncidentRecord createProcessInstanceIncident() {
    elementInstanceState.createInstance(
        new ElementInstance(
            1234, ProcessInstanceIntent.ELEMENT_ACTIVATED, new ProcessInstanceRecord()));

    final var expectedRecord = new IncidentRecord();
    expectedRecord.setElementInstanceKey(1234);
    expectedRecord.setBpmnProcessId(wrapString("process"));
    expectedRecord.setElementId(wrapString("process"));
    expectedRecord.setProcessInstanceKey(4321);
    expectedRecord.setErrorMessage("Error because of error");
    expectedRecord.setErrorType(ErrorType.EXTRACT_VALUE_ERROR);
    return expectedRecord;
  }

  public void assertIncident(
      final IncidentRecord expectedRecord, final IncidentRecord storedRecord) {

    assertThat(expectedRecord.getJobKey()).isEqualTo(storedRecord.getJobKey());
    assertThat(expectedRecord.getElementInstanceKey())
        .isEqualTo(storedRecord.getElementInstanceKey());
    assertThat(expectedRecord.getBpmnProcessIdBuffer())
        .isEqualTo(storedRecord.getBpmnProcessIdBuffer());
    assertThat(expectedRecord.getElementIdBuffer()).isEqualTo(storedRecord.getElementIdBuffer());

    assertThat(expectedRecord.getErrorMessageBuffer())
        .isEqualTo(storedRecord.getErrorMessageBuffer());
    assertThat(expectedRecord.getErrorType()).isEqualTo(storedRecord.getErrorType());
    assertThat(expectedRecord.getTenantId()).isEqualTo(storedRecord.getTenantId());
  }
}
