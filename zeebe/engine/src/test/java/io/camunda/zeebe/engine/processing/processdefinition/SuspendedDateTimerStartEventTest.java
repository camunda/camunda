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
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import org.junit.Rule;
import org.junit.Test;

/**
 * A date timer start event whose date comes due while its definition is suspended fires once on
 * resume. Resuming recreates the timer from the definition, like a deployment does, so a date in
 * the past is due right away. This is the behavior agreed in the kickoff; a repeating timer cannot
 * behave differently, as its cycle starts again from the resume.
 */
public final class SuspendedDateTimerStartEventTest {

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Test
  public void shouldStartOneInstanceOnResumeWhenDateCameDueDuringSuspension() {
    // given - a date timer start event that is suspended before its date
    final var processId = Strings.newRandomValidBpmnId();
    final var date = engine.getClock().getCurrentTime().plus(Duration.ofMinutes(1));
    final long processDefinitionKey =
        engine
            .deployment()
            .withXmlResource(
                Bpmn.createExecutableProcess(processId)
                    .startEvent()
                    .timerWithDate(date.toString())
                    .endEvent()
                    .done())
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).suspend();

    // when - the date passes during the suspension, and the definition is resumed afterwards
    engine.increaseTime(Duration.ofMinutes(2));
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).resume();

    // then - the recreated timer is due right away. The timer checker triggers it asynchronously,
    // so wait for its instance before looking for a second one.
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();

    // and - the date is not repeated: a later, unrelated instance completes without another one
    engine.increaseTime(Duration.ofMinutes(2));
    final var markerId = processId + "-marker";
    engine
        .deployment()
        .withXmlResource(Bpmn.createExecutableProcess(markerId).startEvent().endEvent().done())
        .deploy();
    final long markerKey = engine.processInstance().ofBpmnProcessId(markerId).create();
    assertThat(
            RecordingExporter.records()
                .limit(
                    r ->
                        r.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETED
                            && r.getKey() == markerKey)
                .processInstanceRecords()
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .withProcessDefinitionKey(processDefinitionKey)
                .withElementType(BpmnElementType.PROCESS)
                .count())
        .isEqualTo(1);
  }
}
