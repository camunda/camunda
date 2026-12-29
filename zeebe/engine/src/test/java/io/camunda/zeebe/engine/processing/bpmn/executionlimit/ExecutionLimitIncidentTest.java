/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.CREATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATING;
import static io.camunda.zeebe.protocol.record.value.ErrorType.EXECUTION_LIMIT_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Map;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public final class ExecutionLimitIncidentTest {
  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withEngineConfig(
              config ->
                  config
                      .setExecutionLimitMaxActivations(5)
                      .setExecutionLimitMaxActivationsByType(
                          Map.of(
                              BpmnElementType.EXCLUSIVE_GATEWAY, 0,
                              BpmnElementType.INTERMEDIATE_THROW_EVENT, 3)));

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldStopTheSixthActivationWithTheEngineLimitAlone() {
    assertWorkLoopLimit(0, 0, 5);
  }

  @Test
  public void shouldApplyTheStricterEngineLimitOverTheBpmnValue() {
    assertWorkLoopLimit(0, 10, 5);
  }

  @Test
  public void shouldInheritTheProcessLimitUnlessTheElementOverridesIt() {
    assertWorkLoopLimit(3, 0, 3);
    assertWorkLoopLimit(3, 4, 4);
  }

  @Test
  public void shouldApplyTheEngineLimitForTheElementType() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long instance =
        start(
            processId,
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway("loop")
                .intermediateThrowEvent("throw")
                .serviceTask("work", task -> task.zeebeJobType("work"))
                .connectTo("loop")
                .done());

    // when
    completeWork(instance, 3);

    // then
    assertBreach(instance, "throw", 4, "at most 3", "this is activation 4");
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  @Test
  public void shouldBlockAnotherTokenWhileTheFirstIncidentIsOpen() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long instance =
        start(
            processId,
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .parallelGateway("fork")
                .intermediateThrowEvent("first")
                .exclusiveGateway("merge")
                .serviceTask("work", task -> task.zeebeJobType("work").zeebeMaxActivations(1))
                .endEvent()
                .moveToNode("fork")
                .intermediateThrowEvent("second")
                .connectTo("merge")
                .moveToNode("fork")
                .intermediateThrowEvent("third")
                .connectTo("merge")
                .done());

    // when / then
    assertBreach(instance, "work", 2, "at most 1");
    assertBreach(instance, "work", 3, "another activation", "unresolved execution limit incident");
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  private static void assertWorkLoopLimit(
      final int processMax, final int workMax, final int expectedMax) {
    final var processId = Strings.newRandomValidBpmnId();
    final var process = Bpmn.createExecutableProcess(processId);
    if (processMax > 0) {
      process.zeebeMaxActivations(processMax);
    }
    final var loop = process.startEvent().exclusiveGateway("loop");
    if (processMax > 0) {
      loop.zeebeMaxActivations(Math.max(processMax, workMax) + 1);
    }
    final long instance =
        start(
            processId,
            loop.serviceTask(
                    "work",
                    task -> {
                      task.zeebeJobType("work");
                      if (workMax > 0) {
                        task.zeebeMaxActivations(workMax);
                      }
                    })
                .connectTo("loop")
                .done());

    completeWork(instance, expectedMax);
    assertBreach(
        instance,
        "work",
        expectedMax + 1,
        "at most " + expectedMax,
        "this is activation " + (expectedMax + 1));
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  private static long start(final String processId, final BpmnModelInstance process) {
    ENGINE.deployment().withXmlResource(process).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  private static void completeWork(final long instance, final int iterations) {
    for (int i = 0; i < iterations; i++) {
      final var job =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(instance)
              .withType("work")
              .skip(i)
              .getFirst();
      ENGINE.job().withKey(job.getKey()).complete();
    }
  }

  private static void assertBreach(
      final long instance, final String element, final int attempt, final String... messageParts) {
    final var activation =
        RecordingExporter.processInstanceRecords(ELEMENT_ACTIVATING)
            .withProcessInstanceKey(instance)
            .withElementId(element)
            .skip(attempt - 1)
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
                            && record.getValue() instanceof ProcessInstanceRecordValue
                            && record.getKey() == activation.getKey()))
            .getFirst();
    assertThat(outcome.getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident -> {
              assertThat(incident.getErrorType()).isEqualTo(EXECUTION_LIMIT_EXCEEDED);
              assertThat(incident.getErrorMessage()).contains(messageParts);
            });
  }
}
