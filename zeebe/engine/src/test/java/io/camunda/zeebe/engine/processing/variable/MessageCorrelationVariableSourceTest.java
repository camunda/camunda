/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.variable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that the payload of a message writes. The source names the
 * operation, and the element that caught the message.
 */
public final class MessageCorrelationVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();
  private final String messageName = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceVariableOfMessageCatchEventFromCatchEvent() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .intermediateCatchEvent(
                    "catch", e -> e.message(m -> m.name(messageName).zeebeCorrelationKey("=key")))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("key", "k1").create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    final long catchKey = elementInstanceKey(processInstanceKey, "catch");

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("x", 1))
        .publish();

    // then
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.UNKNOWN, catchKey, "catch"));
  }

  @Test
  public void shouldSourceVariableOfNonInterruptingBoundaryEventFromBoundaryEvent() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .boundaryEvent("boundary")
                .cancelActivity(false)
                .message(m -> m.name(messageName).zeebeCorrelationKey("=key"))
                .endEvent("boundary-end")
                .moveToActivity("task")
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("key", "k1").create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("y", 1))
        .publish();
    final long boundaryKey = elementInstanceKey(processInstanceKey, "boundary");
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId("boundary-end")
        .await();
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // then
    final var source = tuple(VariableOperationType.UNKNOWN, boundaryKey, "boundary");
    assertThat(variableRecords(processInstanceKey, "y"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(boundaryKey, source), tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfEventSubProcessStartEventFromStartEvent() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .eventSubProcess(
                    "event-sub-process",
                    sub ->
                        sub.startEvent("start")
                            .message(m -> m.name(messageName).zeebeCorrelationKey("=key"))
                            .endEvent())
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("key", "k1").create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("m", 1))
        .publish();
    final long startKey = elementInstanceKey(processInstanceKey, "start");

    // then
    assertThat(variableRecords(processInstanceKey, "m"))
        .extracting(MessageCorrelationVariableSourceTest::sourceOf)
        .containsOnly(tuple(VariableOperationType.UNKNOWN, startKey, "start"));
  }

  @Test
  public void shouldSourceVariableOfMessageStartEventFromStartEvent() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent("start")
                .message(messageName)
                .endEvent()
                .done())
        .deploy();

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("m", 1))
        .publish();

    // then
    final long processInstanceKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withBpmnProcessId(processId)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst()
            .getValue()
            .getProcessInstanceKey();
    final long startKey = elementInstanceKey(processInstanceKey, "start");
    assertThat(variableRecords(processInstanceKey, "m"))
        .extracting(MessageCorrelationVariableSourceTest::sourceOf)
        .containsOnly(tuple(VariableOperationType.UNKNOWN, startKey, "start"));
  }

  @Test
  public void shouldSourceVariableOfEventBasedGatewayCatchEventFromCatchEvent() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .eventBasedGateway()
                .intermediateCatchEvent(
                    "catch", e -> e.message(m -> m.name(messageName).zeebeCorrelationKey("=key")))
                .endEvent()
                .moveToLastGateway()
                .intermediateCatchEvent("timer", e -> e.timerWithDuration("PT1H"))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("key", "k1").create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("y", 1))
        .publish();

    // then
    final long catchKey = elementInstanceKey(processInstanceKey, "catch");
    final var source = tuple(VariableOperationType.UNKNOWN, catchKey, "catch");
    assertThat(variableRecords(processInstanceKey, "y"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(catchKey, source), tuple(processInstanceKey, source));
  }

  private static long elementInstanceKey(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getKey();
  }

  /** Returns the variable records until the process instance is completed. */
  private static List<Record<VariableRecordValue>> variableRecords(
      final long processInstanceKey, final String name) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .toList()
        .stream()
        .filter(record -> record.getValue().getName().equals(name))
        .toList();
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
