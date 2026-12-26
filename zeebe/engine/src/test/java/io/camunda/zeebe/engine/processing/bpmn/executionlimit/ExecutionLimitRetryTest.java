/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.CREATED;
import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.RESOLVED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATING;
import static io.camunda.zeebe.protocol.record.value.ErrorType.EXECUTION_LIMIT_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class ExecutionLimitRetryTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();
  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldUseOneRetrySlotForTheResumedActivationWithoutCountingItAgain() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var task = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway("join")
                .serviceTask(task)
                .zeebeJobType(task)
                .zeebeInputExpression("42", "mapped")
                .zeebeMaxActivations(1)
                .zeebeRetryActivations(1)
                .connectTo("join")
                .done())
        .deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE.job().ofInstance(instance).withType(task).complete();
    final var firstBreach = breach(instance, task, -1);
    ENGINE.incident().ofInstance(instance).withKey(firstBreach.getKey()).resolve();
    final var resumedJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withType(task)
            .filter(record -> record.getPosition() > firstBreach.getPosition())
            .getFirst();
    ENGINE.job().withKey(resumedJob.getKey()).complete();
    final var secondBreach = breach(instance, task, firstBreach.getPosition());
    ENGINE.processInstance().withInstanceKey(instance).cancel();

    // then
    assertThat(firstBreach.getValue().getErrorMessage()).contains("at most 1");
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == resumedJob.getPosition())
                .variableRecords()
                .withScopeKey(firstBreach.getValue().getElementInstanceKey())
                .withName("mapped"))
        .singleElement()
        .satisfies(
            mapping -> {
              assertThat(mapping.getIntent()).isEqualTo(VariableIntent.CREATED);
              assertThat(mapping.getPosition()).isGreaterThan(firstBreach.getPosition());
            });
    assertThat(secondBreach.getValue().getElementInstanceKey())
        .isNotEqualTo(firstBreach.getValue().getElementInstanceKey());
    assertThat(
            RecordingExporter.processInstanceRecords(ELEMENT_ACTIVATING)
                .withProcessInstanceKey(instance)
                .withElementId(task)
                .limit(3)
                .map(Record::getKey))
        .doesNotHaveDuplicates();
    assertThat(
            RecordingExporter.incidentRecords(RESOLVED)
                .withRecordKey(secondBreach.getKey())
                .getFirst()
                .getValue()
                .getErrorType())
        .isEqualTo(EXECUTION_LIMIT_EXCEEDED);
  }

  private static Record<IncidentRecordValue> breach(
      final long instance, final String task, final long afterPosition) {
    final var activation =
        RecordingExporter.processInstanceRecords(ELEMENT_ACTIVATING)
            .withProcessInstanceKey(instance)
            .withElementId(task)
            .filter(record -> record.getPosition() > afterPosition)
            .skip(afterPosition < 0 ? 1 : 0)
            .getFirst();
    final var outcome =
        RecordingExporter.records()
            .withSourceRecordPosition(activation.getSourceRecordPosition())
            .filter(
                record ->
                    (record.getIntent() == CREATED
                            && record.getValue() instanceof final IncidentRecordValue incident
                            && incident.getElementInstanceKey() == activation.getKey())
                        || (record.getIntent() == ELEMENT_ACTIVATED
                            && record.getKey() == activation.getKey()
                            && record.getValue() instanceof ProcessInstanceRecordValue))
            .getFirst();
    assertThat(outcome.getIntent()).isEqualTo(CREATED);
    return RecordingExporter.incidentRecords(CREATED).withRecordKey(outcome.getKey()).getFirst();
  }
}
