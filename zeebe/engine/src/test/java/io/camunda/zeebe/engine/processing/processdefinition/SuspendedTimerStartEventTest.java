/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import java.util.function.UnaryOperator;
import org.junit.Rule;
import org.junit.Test;

/**
 * Resuming a definition recreates its timer start events from the definition, like a deployment
 * does. A date that comes due while the definition is suspended is therefore due right away and
 * fires once on resume. A cycle starts again from the resume, so it does not catch up the due dates
 * it missed, and its first instance comes one interval after the resume. This is the behavior
 * agreed in the kickoff.
 */
public final class SuspendedTimerStartEventTest {

  private static final Duration INTERVAL = Duration.ofMinutes(1);

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Test
  public void shouldStartOneInstanceOnResumeWhenDateCameDueDuringSuspension() {
    // given - a date timer start event that is suspended before its date
    final var processId = Strings.newRandomValidBpmnId();
    final var date = engine.getClock().getCurrentTime().plus(INTERVAL);
    final long processDefinitionKey =
        deployTimerStartEvent(processId, start -> start.timerWithDate(date.toString()));
    suspend(processDefinitionKey);

    // when - the date passes during the suspension, and the definition is resumed afterwards
    engine.increaseTime(INTERVAL.multipliedBy(2));
    resume(processDefinitionKey);

    // then - the recreated timer is due right away. The timer checker triggers it asynchronously,
    // so wait for its instance before looking for a second one.
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();

    // and - the date is not repeated: a later, unrelated instance completes without another one
    engine.increaseTime(INTERVAL.multipliedBy(2));
    assertThat(startedInstancesUntilMarkerCompletes(processId, processDefinitionKey))
        .describedAs("instances started by the date")
        .isEqualTo(1);
  }

  @Test
  public void shouldNotCatchUpDueDatesMissedDuringSuspensionOnResume() {
    // given - a cycle timer start event that is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey =
        deployTimerStartEvent(processId, start -> start.timerWithCycle("R/PT1M"));
    suspend(processDefinitionKey);

    // when - several due dates pass during the suspension, and the definition is resumed
    engine.increaseTime(INTERVAL.multipliedBy(5));
    resume(processDefinitionKey);

    // then - nothing was started while suspended, and nothing is caught up on resume
    assertThat(startedInstancesUntilMarkerCompletes(processId + "-before", processDefinitionKey))
        .describedAs("instances started during the suspension and right after the resume")
        .isZero();

    // when - the first interval after the resume passes
    engine.increaseTime(INTERVAL);

    // then - the cycle continues with one instance, as after a deployment
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();
    assertThat(startedInstancesUntilMarkerCompletes(processId + "-after", processDefinitionKey))
        .describedAs("instances started by the first interval after the resume")
        .isEqualTo(1);
  }

  private long deployTimerStartEvent(
      final String processId, final UnaryOperator<StartEventBuilder> timer) {
    return engine
        .deployment()
        .withXmlResource(
            timer.apply(Bpmn.createExecutableProcess(processId).startEvent()).endEvent().done())
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private void suspend(final long processDefinitionKey) {
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).suspend();
  }

  private void resume(final long processDefinitionKey) {
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).resume();
  }

  /**
   * The timer checker triggers due timers asynchronously, so a later, unrelated instance is
   * completed first. Every instance the timer started before that is then in the records.
   */
  private long startedInstancesUntilMarkerCompletes(
      final String markerPrefix, final long processDefinitionKey) {
    final var markerId = markerPrefix + "-marker";
    engine
        .deployment()
        .withXmlResource(Bpmn.createExecutableProcess(markerId).startEvent().endEvent().done())
        .deploy();
    final long markerKey = engine.processInstance().ofBpmnProcessId(markerId).create();
    return RecordingExporter.records()
        .limit(
            r ->
                r.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETED && r.getKey() == markerKey)
        .processInstanceRecords()
        .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withElementType(BpmnElementType.PROCESS)
        .count();
  }
}
