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
import java.time.Duration;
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
  public void shouldSourceVariableOfMessageCatchEventFromMessageCorrelation() {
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
        .containsExactly(tuple(VariableOperationType.MESSAGE_CORRELATION, catchKey, "catch"));
  }

  @Test
  public void shouldSourceVariableOfNonInterruptingBoundaryEventFromMessageCorrelation() {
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
    final var source = tuple(VariableOperationType.MESSAGE_CORRELATION, boundaryKey, "boundary");
    assertThat(variableRecords(processInstanceKey, "y"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(boundaryKey, source), tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfEventSubProcessStartEventFromMessageCorrelation() {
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
    final var source = tuple(VariableOperationType.MESSAGE_CORRELATION, startKey, "start");
    assertThat(variableRecords(processInstanceKey, "m"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactly(tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfMessageStartEventFromMessageCorrelation() {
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
    final var source = tuple(VariableOperationType.MESSAGE_CORRELATION, startKey, "start");
    assertThat(variableRecords(processInstanceKey, "m"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(startKey, source), tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfEventBasedGatewayCatchEventFromMessageCorrelation() {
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
    final var source = tuple(VariableOperationType.MESSAGE_CORRELATION, catchKey, "catch");
    assertThat(variableRecords(processInstanceKey, "y"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(catchKey, source), tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfReceiveTaskFromMessageCorrelation() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .receiveTask(
                    "task", t -> t.message(m -> m.name(messageName).zeebeCorrelationKey("=key")))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("key", "k1").create();
    RecordingExporter.processMessageSubscriptionRecords(ProcessMessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    final long taskKey = elementInstanceKey(processInstanceKey, "task");

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("x", 1))
        .publish();

    // then
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactly(
            tuple(
                processInstanceKey,
                tuple(VariableOperationType.MESSAGE_CORRELATION, taskKey, "task")));
  }

  @Test
  public void shouldSourceVariableOfInterruptingBoundaryEventFromMessageCorrelation() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .boundaryEvent("boundary")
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

    // then
    final long boundaryKey = elementInstanceKey(processInstanceKey, "boundary");
    final var source = tuple(VariableOperationType.MESSAGE_CORRELATION, boundaryKey, "boundary");
    assertThat(variableRecords(processInstanceKey, "y"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(tuple(boundaryKey, source), tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfNonInterruptingEventSubProcessFromMessageCorrelation() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .eventSubProcess(
                    "event-sub-process",
                    sub ->
                        sub.startEvent("start")
                            .interrupting(false)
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
    ENGINE.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // then
    final var source = tuple(VariableOperationType.MESSAGE_CORRELATION, startKey, "start");
    assertThat(variableRecords(processInstanceKey, "m"))
        .extracting(
            record -> record.getValue().getScopeKey(),
            MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactly(tuple(processInstanceKey, source));
  }

  @Test
  public void shouldSourceVariableOfBufferedMessageFromMessageCorrelation() {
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
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withTimeToLive(Duration.ofMinutes(1))
        .withVariables(Map.of("x", 1))
        .publish();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("key", "k1").create();

    // then
    final long catchKey = elementInstanceKey(processInstanceKey, "catch");
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.MESSAGE_CORRELATION, catchKey, "catch"));
  }

  @Test
  public void shouldSourceVariableOfMessageCorrelateRequestFromMessageCorrelation() {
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
        .messageCorrelation()
        .withName(messageName)
        .withCorrelationKey("k1")
        .withVariables(Map.of("x", 1))
        .correlate();

    // then
    assertThat(variableRecords(processInstanceKey, "x"))
        .extracting(MessageCorrelationVariableSourceTest::sourceOf)
        .containsExactly(tuple(VariableOperationType.MESSAGE_CORRELATION, catchKey, "catch"));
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
