/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.timer;

import static io.camunda.zeebe.protocol.record.intent.IncidentIntent.CREATED;
import static io.camunda.zeebe.protocol.record.intent.TimerIntent.TRIGGERED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeExecutionLimitDefinition;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import java.util.List;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public class ExecutionLimitTimerTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();
  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldHoldCyclicBoundaryTimerWithoutDelayingAnUnrelatedTimer() {
    // given
    final long instance = startProcessWithTimers(false);
    final var incident = fireUntilBlocked(instance, "cycle");

    // when
    ENGINE.increaseTime(Duration.ofSeconds(15));
    RecordingExporter.timerRecords(TRIGGERED)
        .withProcessInstanceKey(instance)
        .withHandlerNodeId("unrelated")
        .await();
    final var resolved =
        ENGINE.incident().ofInstance(instance).withKey(incident.getKey()).resolve();
    ENGINE.increaseTime(Duration.ofSeconds(2));

    // then
    final var thirdTrigger =
        RecordingExporter.timerRecords(TRIGGERED)
            .withProcessInstanceKey(instance)
            .withHandlerNodeId("cycle")
            .skip(2)
            .getFirst();
    assertThat(thirdTrigger.getPosition()).isGreaterThan(resolved.getPosition());
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  @Test
  public void shouldHoldTimerWhenItsEventSubprocessIsBlocked() {
    // given
    final long instance = startProcessWithTimers(true);
    final var incident = fireUntilBlocked(instance, "subprocess");

    // when
    ENGINE.increaseTime(Duration.ofSeconds(15));
    RecordingExporter.timerRecords(TRIGGERED)
        .withProcessInstanceKey(instance)
        .withHandlerNodeId("unrelated")
        .await();
    final var resolved =
        ENGINE.incident().ofInstance(instance).withKey(incident.getKey()).resolve();
    ENGINE.increaseTime(Duration.ofSeconds(2));

    // then
    final var thirdTrigger =
        RecordingExporter.timerRecords(TRIGGERED)
            .withProcessInstanceKey(instance)
            .withHandlerNodeId("cycle")
            .skip(2)
            .getFirst();
    assertThat(thirdTrigger.getPosition()).isGreaterThan(resolved.getPosition());
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  @Test
  public void shouldRejectAlreadyQueuedTriggerWhileTargetIsBlocked() {
    // given
    final long instance = startProcessWithTimers(false);
    final var incident = fireUntilBlocked(instance, "cycle");
    final var pendingTimer =
        RecordingExporter.timerRecords(TimerIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withHandlerNodeId("cycle")
            .skip(2)
            .getFirst();

    // when
    ENGINE.writeRecords(
        RecordToWrite.command()
            .timer(TimerIntent.TRIGGER, pendingTimer.getValue())
            .key(pendingTimer.getKey()));

    // then
    final var outcome =
        RecordingExporter.timerRecords()
            .withRecordKey(pendingTimer.getKey())
            .filter(
                record ->
                    record.getIntent() == TRIGGERED
                        || record.getRecordType() == RecordType.COMMAND_REJECTION)
            .getFirst();
    assertThat(outcome.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    ENGINE.incident().ofInstance(instance).withKey(incident.getKey()).resolve();
    ENGINE.increaseTime(Duration.ofSeconds(10));
    RecordingExporter.timerRecords(TRIGGERED).withRecordKey(pendingTimer.getKey()).await();
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  @Test
  public void shouldRecheckRejectedFinalTimerOccurrenceAfterIncidentResolution() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .subProcess("scopes")
                .multiInstance(mi -> mi.parallel().zeebeInputCollection("=items"))
                .embeddedSubProcess()
                .startEvent()
                .serviceTask("wait", task -> task.zeebeJobType(processId))
                .boundaryEvent("cycle")
                .cancelActivity(false)
                .timerWithCycle("R2/PT1M")
                .zeebeMaxActivations(2)
                .endEvent()
                .moveToActivity("wait")
                .endEvent()
                .subProcessDone()
                .endEvent()
                .done())
        .deploy();
    final long instance =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", List.of(1, 2))
            .create();
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(instance)
        .withHandlerNodeId("cycle")
        .skip(1)
        .getFirst();
    ENGINE.increaseTime(Duration.ofMinutes(1));
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(instance)
        .withHandlerNodeId("cycle")
        .skip(3)
        .getFirst();

    // when
    ENGINE.increaseTime(Duration.ofMinutes(1));
    final var incident =
        RecordingExporter.incidentRecords(CREATED)
            .withProcessInstanceKey(instance)
            .withElementId("cycle")
            .getFirst();
    final var rejected =
        RecordingExporter.timerRecords(TimerIntent.TRIGGER)
            .withProcessInstanceKey(instance)
            .withHandlerNodeId("cycle")
            .onlyCommandRejections()
            .getFirst();
    final var resolved =
        ENGINE.incident().ofInstance(instance).withKey(incident.getKey()).resolve();
    ENGINE.increaseTime(Duration.ofSeconds(2));

    // then
    final var triggered =
        RecordingExporter.timerRecords(TRIGGERED).withRecordKey(rejected.getKey()).getFirst();
    assertThat(triggered.getPosition()).isGreaterThan(resolved.getPosition());
    assertThat(triggered.getValue().getRepetitions()).isOne();
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  private static long startProcessWithTimers(final boolean eventSubprocess) {
    final var processId = Strings.newRandomValidBpmnId();
    final var model = Bpmn.createExecutableProcess(processId);
    final var task = model.startEvent().serviceTask("wait", t -> t.zeebeJobType(processId));
    task.endEvent();
    task.boundaryEvent("unrelated")
        .cancelActivity(false)
        .timerWithDuration("PT25S")
        .endEvent("unrelated-end");
    if (eventSubprocess) {
      model.eventSubProcess(
          "subprocess",
          subprocess ->
              subprocess
                  .addExtensionElement(
                      ZeebeExecutionLimitDefinition.class, limit -> limit.setMaxActivations("1"))
                  .startEvent("cycle")
                  .interrupting(false)
                  .timerWithCycle("R/PT10S")
                  .endEvent());
    } else {
      task.boundaryEvent("cycle")
          .cancelActivity(false)
          .timerWithCycle("R/PT10S")
          .zeebeMaxActivations(1)
          .endEvent("cycle-end");
    }
    ENGINE.deployment().withXmlResource(model.done()).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  private static Record<IncidentRecordValue> fireUntilBlocked(
      final long instance, final String elementId) {
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(instance)
        .withHandlerNodeId("cycle")
        .await();
    ENGINE.increaseTime(Duration.ofSeconds(10));
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessInstanceKey(instance)
        .withHandlerNodeId("cycle")
        .skip(1)
        .await();
    ENGINE.increaseTime(Duration.ofSeconds(10));
    return RecordingExporter.incidentRecords(CREATED)
        .withProcessInstanceKey(instance)
        .withElementId(elementId)
        .withErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
        .getFirst();
  }
}
