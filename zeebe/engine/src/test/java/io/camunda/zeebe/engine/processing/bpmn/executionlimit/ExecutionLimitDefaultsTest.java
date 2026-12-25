/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.Map;
import org.junit.ClassRule;
import org.junit.Test;

public class ExecutionLimitDefaultsTest {
  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Test
  public void shouldCompleteTwoHundredIterationsWithoutAConfiguredLimit() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long instance = startLoop(processId, 0);

    // when
    for (int i = 0; i < 200; i++) {
      completeIteration(instance, i, i < 199);
    }

    // then
    final var completed =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withRecordKey(instance)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == completed.getPosition())
                .processInstanceRecords()
                .withProcessInstanceKey(instance)
                .withElementId("work")
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATING))
        .hasSize(200);
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == completed.getPosition())
                .incidentRecords()
                .withProcessInstanceKey(instance))
        .isEmpty();
  }

  @Test
  public void shouldApplyABpmnLimitWithTheEngineLimitDisabled() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long instance = startLoop(processId, 3);

    // when
    for (int i = 0; i < 3; i++) {
      completeIteration(instance, i, true);
    }

    // then
    final var activation =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(instance)
            .withElementId("work")
            .skip(3)
            .getFirst();
    final var outcome =
        RecordingExporter.records()
            .filter(
                record ->
                    (record.getIntent() == IncidentIntent.CREATED
                            && record.getValue() instanceof final IncidentRecordValue incident
                            && incident.getElementInstanceKey() == activation.getKey())
                        || (record.getIntent() == JobIntent.CREATED
                            && record.getValue() instanceof final JobRecordValue job
                            && job.getElementInstanceKey() == activation.getKey()))
            .getFirst();
    assertThat(outcome.getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident -> {
              assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED);
              assertThat(incident.getErrorMessage()).contains("this is activation 4");
            });
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  private static long startLoop(final String processId, final int max) {
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway("join")
                .serviceTask(
                    "work",
                    task -> {
                      task.zeebeJobType(processId);
                      if (max > 0) {
                        task.zeebeMaxActivations(max);
                      }
                    })
                .exclusiveGateway("repeat")
                .defaultFlow()
                .endEvent()
                .moveToLastExclusiveGateway()
                .conditionExpression("shouldRepeat")
                .connectTo("join")
                .done())
        .deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  private static void completeIteration(
      final long instance, final int index, final boolean shouldRepeat) {
    final var job =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .skip(index)
            .getFirst();
    ENGINE
        .job()
        .withKey(job.getKey())
        .withVariables(Map.of("shouldRepeat", shouldRepeat))
        .complete();
  }
}
