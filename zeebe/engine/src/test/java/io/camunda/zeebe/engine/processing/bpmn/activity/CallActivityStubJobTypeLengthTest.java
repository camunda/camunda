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

/** Runs with a low job type length limit, which the engine configuration shares per class. */
public final class CallActivityStubJobTypeLengthTest {

  private static final int MAX_JOB_TYPE_LENGTH = 50;

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withEngineConfig(config -> config.setMaxWorkerTypeLength(MAX_JOB_TYPE_LENGTH));

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldRaiseIncidentWhenStubJobTypeExceedsMaxLength() {
    // given a listed BPMN process id that makes the stub job type exceed the limit
    final var parentId = Strings.newRandomValidBpmnId();
    final var longBpmnProcessId = "p".repeat(MAX_JOB_TYPE_LENGTH);
    deploy(parentId, longBpmnProcessId);

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withRuntimeStubCallActivitiesInstruction(longBpmnProcessId)
            .create();

    // then
    final var incidentRecord =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final var incident = incidentRecord.getValue();
    assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXTRACT_VALUE_ERROR);
    assertThat(incident.getErrorMessage())
        .contains("called BPMN process id '%s'".formatted(longBpmnProcessId))
        .contains("maximum length of %d".formatted(MAX_JOB_TYPE_LENGTH));
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == incidentRecord.getPosition())
                .jobRecords()
                .withIntent(JobIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .withJobKind(JobKind.CALL_ACTIVITY_STUB)
                .exists())
        .describedAs("Expected no stub job")
        .isFalse();
  }

  private static void deploy(final String parentId, final String calledBpmnProcessId) {
    ENGINE
        .deployment()
        .withXmlResource(
            Strings.newRandomValidBpmnId() + ".bpmn",
            Bpmn.createExecutableProcess(parentId)
                .startEvent()
                .callActivity("call", c -> c.zeebeProcessId(calledBpmnProcessId))
                .endEvent()
                .done())
        .deploy();
  }
}
