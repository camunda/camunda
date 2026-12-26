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
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;

public final class ExecutionLimitParallelMultiInstanceTest {
  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withEngineConfig(
              config ->
                  config.setExecutionLimitMaxActivationsByType(
                      Map.of(BpmnElementType.SERVICE_TASK, 4)));

  @Test
  public void shouldUseCreatedAndActiveChildrenInCompletionCondition() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    task ->
                        task.zeebeJobType(processId)
                            .multiInstance(
                                loop ->
                                    loop.parallel()
                                        .zeebeInputCollectionExpression("[1,2,3,4,5,6]")
                                        .completionCondition(
                                            "= numberOfInstances = 5 and numberOfActiveInstances = 1"
                                                + " and numberOfCompletedInstances = 4")))
                .endEvent()
                .done())
        .deploy();
    final var instance = engine.processInstance().ofBpmnProcessId(processId).create();
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(instance)
            .getFirst();

    // when
    for (int i = 0; i < 4; i++) {
      engine.job().withKey(jobKey(instance, i)).complete();
    }

    // then
    final var records =
        RecordingExporter.processInstanceRecords()
            .withProcessInstanceKey(instance)
            .limitToProcessInstanceCompleted()
            .toList();
    assertThat(records)
        .filteredOn(
            record ->
                record.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATING
                    && record.getValue().getBpmnElementType() == BpmnElementType.SERVICE_TASK)
        .hasSize(5);
    assertThat(records)
        .anySatisfy(
            record -> {
              assertThat(record.getIntent()).isEqualTo(ProcessInstanceIntent.ELEMENT_TERMINATED);
              assertThat(record.getKey()).isEqualTo(incident.getValue().getElementInstanceKey());
            });
  }

  @Test
  public void shouldResumeRemainingChildrenAfterRestartWithHigherEngineLimit() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task",
                    task ->
                        task.zeebeJobType(processId)
                            .multiInstance(
                                loop ->
                                    loop.parallel()
                                        .zeebeInputCollectionExpression("[1,2,3,4,5,6]")))
                .endEvent()
                .done())
        .deploy();
    final var instance = engine.processInstance().ofBpmnProcessId(processId).create();
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(instance)
            .getFirst();
    assertThat(incident.getValue().getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED);
    assertThat(incident.getValue().getElementId()).isEqualTo("task");
    final var existingJobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .limit(4)
            .map(record -> record.getKey())
            .toList();

    // when
    engine.stop();
    engine.withEngineConfig(
        config ->
            config.setExecutionLimitMaxActivationsByType(Map.of(BpmnElementType.SERVICE_TASK, 60)));
    engine.start();
    final var resolved =
        engine.incident().ofInstance(instance).withKey(incident.getKey()).resolve();
    for (final var job : existingJobs) {
      engine.job().withKey(job).complete();
    }
    for (int i = 0; i < 2; i++) {
      final var job =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(instance)
              .filter(record -> record.getPosition() > resolved.getPosition())
              .skip(i)
              .getFirst();
      engine.job().withKey(job.getKey()).complete();
    }

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(instance)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withElementType(BpmnElementType.SERVICE_TASK))
        .hasSize(6);
  }

  private static long jobKey(final long instance, final int index) {
    return RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(instance)
        .skip(index)
        .getFirst()
        .getKey();
  }
}
