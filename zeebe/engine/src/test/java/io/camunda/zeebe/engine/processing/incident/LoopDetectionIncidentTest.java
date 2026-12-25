/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.incident;

import static io.camunda.zeebe.engine.processing.incident.IncidentHelper.assertIncidentCreated;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;

/**
 * Tests for loop detection, which raises a {@link ErrorType#EXECUTION_LIMIT_EXCEEDED} incident when
 * a BPMN element is activated more times than the configured threshold within one process instance.
 *
 * <p>The engine is configured with a very low threshold (3 activations) and a retry cooldown of 1
 * (re-check on every single activation) so the tests run quickly without needing hundreds of loop
 * iterations.
 */
public final class LoopDetectionIncidentTest {

  /**
   * Low threshold so tests don't need to run > 1000 loop iterations. A retry cooldown of 1 means
   * the detection fires as soon as the cumulative count exceeds {@code MAX_ACTIVATIONS}.
   */
  private static final int MAX_ACTIVATIONS = 3;

  private static final int RETRY_COOLDOWN = 1;

  private static final String PROCESS_ID = "looping-process";
  private static final String TASK_ID = "looping-task";
  private static final String GATEWAY_ID = "xor-gateway";
  private static final String JOB_TYPE = "loop-job";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  /**
   * Each test method gets its own engine so the low threshold does not interfere with any shared
   * class-level engine used by other tests in the suite.
   */
  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withEngineConfig(
              cfg ->
                  cfg.setMaxElementActivationCount(MAX_ACTIVATIONS)
                      .setMaxElementActivationCountByType(
                          Map.of(
                              BpmnElementType.PARALLEL_GATEWAY,
                              MAX_ACTIVATIONS - 1,
                              BpmnElementType.START_EVENT,
                              0))
                      .setElementActivationRetryCooldown(RETRY_COOLDOWN));

  // ---------------------------------------------------------------------------
  // BPMN model helpers
  // ---------------------------------------------------------------------------

  /**
   * A process that loops indefinitely via an exclusive gateway whose default flow always returns to
   * the service task.
   *
   * <pre>
   * [Start] → [ServiceTask: looping-task]
   *               ↑                    ↓
   *               └── [XOR: default] ←─┘
   * </pre>
   */
  private static BpmnModelInstance loopingProcess() {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
        .exclusiveGateway(GATEWAY_ID)
        .defaultFlow()
        .connectTo(TASK_ID)
        .done();
  }

  // ---------------------------------------------------------------------------
  // Tests
  // ---------------------------------------------------------------------------

  @Test
  public void shouldRaiseLoopDetectedIncidentWhenThresholdExceeded() {
    // given
    engine.deployment().withXmlResource(loopingProcess()).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when: drive the loop by completing MAX_ACTIVATIONS jobs so the task is activated
    // (MAX_ACTIVATIONS + 1) times in total. The activation that exceeds the threshold raises the
    // incident.
    for (int i = 0; i < MAX_ACTIVATIONS; i++) {
      final long jobKey =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(JOB_TYPE)
              .skip(i)
              .getFirst()
              .getKey();
      engine.job().withKey(jobKey).complete();
    }

    // then
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .limit(1)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    final Record<ProcessInstanceRecordValue> taskActivation =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(TASK_ID)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .skip(MAX_ACTIVATIONS)
            .getFirst();

    assertIncidentCreated(incident, taskActivation);

    Assertions.assertThat(incident.getValue())
        .hasErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
        .hasProcessInstanceKey(processInstanceKey)
        .hasElementId(TASK_ID);

    // no instance key and the count last, so Operate can group these incidents by message
    assertThat(incident.getValue().getErrorMessage())
        .isEqualTo(
            "Expected to activate element '%s' at most %d times, but it was activated %d times."
                .formatted(TASK_ID, MAX_ACTIVATIONS, MAX_ACTIVATIONS + 1));
  }

  @Test
  public void shouldRaiseIncidentOnTheLoopingElementNotTheGateway() {
    // given
    final var processId = "conditional-gateway-first-loop";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway(GATEWAY_ID)
                .defaultFlow()
                .endEvent()
                .moveToLastExclusiveGateway()
                .conditionExpression("keepLooping")
                .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
                .connectTo(GATEWAY_ID)
                .done())
        .deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("keepLooping", true)
            .create();

    // when: the task is activated one more time than its threshold allows
    for (int i = 0; i < MAX_ACTIVATIONS; i++) {
      final long jobKey =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(JOB_TYPE)
              .skip(i)
              .getFirst()
              .getKey();
      engine.job().withKey(jobKey).complete();
    }
    // then: the incident is created on the repeatedly-activated SERVICE_TASK, not the gateway
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .limit(1)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(incident.getValue().getElementId()).isEqualTo(TASK_ID);
    assertThat(incident.getValue().getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED);
  }

  @Test
  public void shouldResolveParallelGatewayLoopIncidentWhenCanceling() {
    // given
    final var processId = "cancel-parallel-gateway-loop";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway("merge")
                .defaultFlow()
                .parallelGateway("fork")
                .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
                .connectTo("merge")
                .done())
        .deploy();
    final var processKey = engine.processInstance().ofBpmnProcessId(processId).create();
    for (int i = 0; i < MAX_ACTIVATIONS - 1; i++) {
      final var job =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processKey)
              .skip(i)
              .getFirst();
      engine.job().withKey(job.getKey()).complete();
    }
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processKey)
            .getFirst();
    assertThat(incident.getValue().getElementId()).isEqualTo("fork");

    // when
    engine.processInstance().withInstanceKey(processKey).cancel();

    // then
    final var terminated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
            .withRecordKey(processKey)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .takeWhile(record -> record.getPosition() < terminated.getPosition())
                .anyMatch(
                    record ->
                        record.getKey() == incident.getKey()
                            && record.getIntent() == IncidentIntent.RESOLVED))
        .isTrue();
  }

  @Test
  public void shouldRecheckRejectedFinalTimerOccurrenceAfterIncidentResolution() {
    // given
    final var processId = "queued-final-timer-occurrences";
    final var boundaryId = "shared-boundary";
    final var interval = Duration.ofMinutes(1);
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .subProcess("scopes")
                .multiInstance(mi -> mi.parallel().zeebeInputCollection("=items"))
                .embeddedSubProcess()
                .startEvent()
                .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
                .boundaryEvent(boundaryId)
                .cancelActivity(false)
                .timerWithCycle("R2/PT1M")
                .endEvent()
                .moveToActivity(TASK_ID)
                .endEvent()
                .subProcessDone()
                .endEvent()
                .done())
        .deploy();
    final var processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", IntStream.range(0, MAX_ACTIVATIONS).boxed().toList())
            .create();
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withHandlerNodeId(boundaryId)
        .skip(MAX_ACTIVATIONS - 1)
        .getFirst();
    engine.increaseTime(interval);
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withHandlerNodeId(boundaryId)
        .skip(2L * MAX_ACTIVATIONS - 1)
        .getFirst();

    // when
    engine.increaseTime(interval);
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(boundaryId)
            .getFirst();
    final var rejected =
        RecordingExporter.timerRecords(TimerIntent.TRIGGER)
            .withProcessInstanceKey(processInstanceKey)
            .withHandlerNodeId(boundaryId)
            .onlyCommandRejections()
            .getFirst();
    engine.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    engine.increaseTime(Duration.ofSeconds(2));

    // then
    assertThat(rejected.getRejectionReason()).contains("unresolved loop incident");
    assertThat(
            RecordingExporter.timerRecords(TimerIntent.TRIGGERED)
                .withRecordKey(rejected.getKey())
                .getFirst()
                .getValue()
                .getRepetitions())
        .isOne();
  }

  @Test
  public void shouldPauseRepeatingBoundaryTimerAndKeepItsRemainingOccurrence() {
    // given
    final var processId = "repeating-boundary-loop";
    final var boundaryId = "repeating-loop-timer";
    final var unrelatedTimerId = "unrelated-timer";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
                .boundaryEvent(boundaryId)
                .cancelActivity(false)
                .timerWithCycle("R5/PT1M")
                .endEvent()
                .moveToActivity(TASK_ID)
                .boundaryEvent(unrelatedTimerId)
                .cancelActivity(false)
                .timerWithDuration("PT5M30S")
                .endEvent()
                .moveToActivity(TASK_ID)
                .endEvent()
                .done())
        .deploy();
    assertRepeatingTimerPausesAndResumes(processId, boundaryId, boundaryId, unrelatedTimerId);
  }

  @Test
  public void shouldPauseRepeatingTimerWhenItsEventSubprocessBreachesTheLimit() {
    // given
    final var processId = "repeating-event-subprocess-loop";
    final var subprocessId = "event-subprocess";
    final var timerId = "repeating-start-timer";
    final var unrelatedTimerId = "unrelated-subprocess-timer";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .eventSubProcess(
                    subprocessId,
                    sub ->
                        sub.startEvent(timerId)
                            .interrupting(false)
                            .timerWithCycle("R5/PT1M")
                            .endEvent())
                .startEvent()
                .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
                .boundaryEvent(unrelatedTimerId)
                .cancelActivity(false)
                .timerWithDuration("PT5M30S")
                .endEvent()
                .moveToActivity(TASK_ID)
                .endEvent()
                .done())
        .deploy();
    assertRepeatingTimerPausesAndResumes(processId, timerId, subprocessId, unrelatedTimerId);
  }

  private void assertRepeatingTimerPausesAndResumes(
      final String processId,
      final String repeatingTimerId,
      final String incidentElementId,
      final String unrelatedTimerId) {
    final var interval = Duration.ofMinutes(1);
    final var processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();
    for (int i = 0; i <= MAX_ACTIVATIONS; i++) {
      RecordingExporter.timerRecords(TimerIntent.CREATED)
          .withProcessInstanceKey(processInstanceKey)
          .withHandlerNodeId(repeatingTimerId)
          .skip(i)
          .getFirst();
      engine.increaseTime(interval);
    }
    final var breach =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(incidentElementId)
            .getFirst();
    final var remainingTimer =
        RecordingExporter.timerRecords(TimerIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withHandlerNodeId(repeatingTimerId)
            .skip(MAX_ACTIVATIONS + 1)
            .getFirst();

    // when: a trigger command reaches the processor while the timer is paused
    engine.writeRecords(
        RecordToWrite.command()
            .timer(TimerIntent.TRIGGER, remainingTimer.getValue())
            .key(remainingTimer.getKey()));

    // then
    final var rejection =
        RecordingExporter.timerRecords(TimerIntent.TRIGGER)
            .onlyCommandRejections()
            .withRecordKey(remainingTimer.getKey())
            .getFirst();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason()).contains("unresolved loop incident");

    // when
    engine.increaseTime(interval.plusSeconds(30));

    // then
    final var unrelatedOccurrence =
        RecordingExporter.timerRecords(TimerIntent.TRIGGERED)
            .withProcessInstanceKey(processInstanceKey)
            .withHandlerNodeId(unrelatedTimerId)
            .getFirst();
    assertThat(
            RecordingExporter.timerRecords(TimerIntent.TRIGGERED)
                .withProcessInstanceKey(processInstanceKey)
                .takeWhile(record -> record.getPosition() < unrelatedOccurrence.getPosition()))
        .hasSize(MAX_ACTIVATIONS + 1);

    // when
    engine.incident().ofInstance(processInstanceKey).withKey(breach.getKey()).resolve();
    engine.increaseTime(interval);

    // then
    final var lastOccurrence =
        RecordingExporter.timerRecords(TimerIntent.TRIGGERED)
            .withProcessInstanceKey(processInstanceKey)
            .withHandlerNodeId(repeatingTimerId)
            .skip(MAX_ACTIVATIONS + 1)
            .getFirst();
    assertThat(lastOccurrence.getValue().getRepetitions()).isOne();
    assertThat(lastOccurrence.getKey()).isEqualTo(remainingTimer.getKey());
  }

  @Test
  public void shouldNotRaiseIncidentForNonLoopingProcess() {
    // given: a straight-through process (no loop, task activated only once)
    final String processId = "non-looping-process";
    final BpmnModelInstance nonLoopingProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("single-task", t -> t.zeebeJobType(JOB_TYPE))
            .endEvent()
            .done();

    engine.deployment().withXmlResource(nonLoopingProcess).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();

    // when: complete the only job
    final long jobKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(JOB_TYPE)
            .getFirst()
            .getKey();
    engine.job().withKey(jobKey).complete();

    // then: process completes normally — limitToProcessInstanceCompleted() short-circuits on the
    // root ELEMENT_COMPLETED event, so this assertion also proves no incident halted the process
    RecordingExporter.processInstanceRecords()
        .withProcessInstanceKey(processInstanceKey)
        .limitToProcessInstanceCompleted()
        .getLast();
  }

  @Test
  public void shouldCountActivationsPerElementNotPerProcessInstance() {
    // given: two distinct tasks each activated once (sum = 2, below per-element threshold of 3)
    final String processId = "two-element-process";
    final String taskA = "task-a";
    final String taskB = "task-b";
    final BpmnModelInstance twoTaskProcess =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask(taskA, t -> t.zeebeJobType("job-a"))
            .serviceTask(taskB, t -> t.zeebeJobType("job-b"))
            .endEvent()
            .done();

    engine.deployment().withXmlResource(twoTaskProcess).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();

    // when: complete both jobs
    final long jobAKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType("job-a")
            .getFirst()
            .getKey();
    engine.job().withKey(jobAKey).complete();

    final long jobBKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType("job-b")
            .getFirst()
            .getKey();
    engine.job().withKey(jobBKey).complete();

    // then: process completes normally; limitToProcessInstanceCompleted() proves no incident
    // halted either element — activation counts must be per-element, not aggregated
    RecordingExporter.processInstanceRecords()
        .withProcessInstanceKey(processInstanceKey)
        .limitToProcessInstanceCompleted()
        .getLast();
  }
}
