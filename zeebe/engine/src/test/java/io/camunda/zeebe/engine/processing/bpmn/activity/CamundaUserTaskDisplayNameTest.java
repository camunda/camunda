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
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.UserTaskBuilder;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.apache.logging.log4j.Level;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public final class CamundaUserTaskDisplayNameTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String PROCESS_ID = "process";
  private static final String FAMILY = "👨‍👩‍👧‍👦";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private static BpmnModelInstance process(final Consumer<UserTaskBuilder> consumer) {
    final var builder =
        Bpmn.createExecutableProcess(PROCESS_ID).startEvent().userTask("task").zeebeUserTask();
    consumer.accept(builder);
    return builder.endEvent().done();
  }

  private static long createInstance(
      final Consumer<UserTaskBuilder> userTask, final Map<String, Object> variables) {
    ENGINE.deployment().withXmlResource(process(userTask)).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).withVariables(variables).create();
  }

  private static String displayNameOf(final long processInstanceKey) {
    return RecordingExporter.userTaskRecords(UserTaskIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .getFirst()
        .getValue()
        .getDisplayName();
  }

  private static void assertCreatedWithoutDisplayNameAndIncident(final long processInstanceKey) {
    assertThat(displayNameOf(processInstanceKey)).isEmpty();

    ENGINE.userTask().ofInstance(processInstanceKey).complete();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();

    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    records.incidentRecords().withProcessInstanceKey(processInstanceKey).exists()))
        .isFalse();
  }

  @Test
  public void shouldEvaluateDisplayNameExpression() {
    // when
    final long pik =
        createInstance(
            b -> b.zeebeDisplayNameExpression("\"Order \" + orderNumber"),
            Map.of("orderNumber", "A12"));

    // then
    assertThat(displayNameOf(pik)).isEqualTo("Order A12");
  }

  @Test
  public void shouldStoreLiteralDisplayNameAsIs() {
    // when and then
    assertThat(displayNameOf(createInstance(b -> b.zeebeDisplayName("Review order"), Map.of())))
        .isEqualTo("Review order");
    assertThat(displayNameOf(createInstance(b -> b.zeebeDisplayName("123"), Map.of())))
        .isEqualTo("123");
    assertThat(displayNameOf(createInstance(b -> b.zeebeDisplayName("Order \" +"), Map.of())))
        .isEqualTo("Order \" +");
  }

  @Test
  public void shouldEvaluateBusinessIdInDisplayName() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                b ->
                    b.zeebeDisplayNameExpression(
                        "\"Order \" + camunda.processInstance.businessId")))
        .deploy();

    // when
    final long pik =
        ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).withBusinessId("A12BH98").create();

    // then
    assertThat(displayNameOf(pik)).isEqualTo("Order A12BH98");
  }

  @Test
  public void shouldSeeInputMappingVariable() {
    // when
    final long pik =
        createInstance(
            b -> b.zeebeInputExpression("\"mapped\"", "local").zeebeDisplayNameExpression("local"),
            Map.of());

    // then
    assertThat(displayNameOf(pik)).isEqualTo("mapped");
  }

  @Test
  public void shouldSeeStartExecutionListenerVariable() {
    // when
    final long pik =
        createInstance(
            b -> b.zeebeStartExecutionListener("el").zeebeDisplayNameExpression("fromListener"),
            Map.of());

    ENGINE.job().ofInstance(pik).withType("el").withVariable("fromListener", "L1").complete();

    // then
    assertThat(displayNameOf(pik)).isEqualTo("L1");
  }

  @Test
  public void shouldSeeMultiInstanceInputElement() {
    // when
    final long pik =
        createInstance(
            b ->
                b.zeebeDisplayNameExpression("\"Item \" + item")
                    .multiInstance(
                        m ->
                            m.zeebeInputCollectionExpression("[\"a\",\"b\"]")
                                .zeebeInputElement("item")),
            Map.of());

    // then
    final List<String> names =
        RecordingExporter.userTaskRecords(UserTaskIntent.CREATED)
            .withProcessInstanceKey(pik)
            .limit(2)
            .map(r -> r.getValue().getDisplayName())
            .toList();

    assertThat(names).containsExactlyInAnyOrder("Item a", "Item b");
  }

  @Test
  public void shouldSetDisplayNameBeforeCreatingListener() {
    // when
    final long pik =
        createInstance(
            b ->
                b.zeebeDisplayNameExpression("\"Order \" + orderNumber")
                    .zeebeTaskListener(l -> l.creating().type("tl")),
            Map.of("orderNumber", "A12"));

    // then
    final var creating =
        RecordingExporter.userTaskRecords(UserTaskIntent.CREATING)
            .withProcessInstanceKey(pik)
            .getFirst();
    assertThat(creating.getValue().getDisplayName()).isEqualTo("Order A12");

    final long listenerJobKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(pik)
            .withType("tl")
            .getFirst()
            .getKey();
    ENGINE.job().withKey(listenerJobKey).complete();

    assertThat(displayNameOf(pik)).isEqualTo("Order A12");
  }

  @Test
  public void shouldCreateTaskWithoutDisplayNameWhenVariableIsMissing() {
    // when and then
    assertCreatedWithoutDisplayNameAndIncident(
        createInstance(b -> b.zeebeDisplayNameExpression("missingVar"), Map.of()));
  }

  @Test
  public void shouldCreateTaskWithoutDisplayNameWhenResultIsNumber() {
    // when and then
    assertCreatedWithoutDisplayNameAndIncident(
        createInstance(b -> b.zeebeDisplayNameExpression("42"), Map.of()));
  }

  @Test
  public void shouldCreateTaskWithoutDisplayNameWhenResultIsList() {
    // when and then
    assertCreatedWithoutDisplayNameAndIncident(
        createInstance(b -> b.zeebeDisplayNameExpression("[1,2]"), Map.of()));
  }

  @Test
  public void shouldCreateTaskWithoutDisplayNameWhenFunctionFails() {
    // when and then
    assertCreatedWithoutDisplayNameAndIncident(
        createInstance(b -> b.zeebeDisplayNameExpression("unknownFunction()"), Map.of()));
  }

  @Test
  public void shouldCreateTaskWithoutDisplayNameWhenResultIsEmpty() {
    // when and then
    assertCreatedWithoutDisplayNameAndIncident(
        createInstance(b -> b.zeebeDisplayNameExpression("\"\""), Map.of()));
  }

  @Test
  public void shouldRejectDeploymentWhenDisplayNameHasSyntaxError() {
    // when
    final var deployment =
        ENGINE
            .deployment()
            .withXmlResource(process(b -> b.zeebeDisplayNameExpression("a & b")))
            .expectRejection()
            .deploy();

    // then
    assertThat(deployment.getIntent()).isEqualTo(DeploymentIntent.CREATE);
    assertThat(deployment.getRejectionType()).isEqualTo(RejectionType.INVALID_ARGUMENT);
    assertThat(deployment.getRejectionReason())
        .contains("Element: task > extensionElements > displayNameDefinition")
        .contains("failed to parse expression 'a & b'");
  }

  @Test
  public void shouldLogFailedEvaluationAtWarn() {
    try (final var logs =
        LogCapturer.capturing("io.camunda.zeebe.engine.processing.bpmn.behavior", Level.WARN)) {
      // when
      final long pik = createInstance(b -> b.zeebeDisplayNameExpression("missingVar"), Map.of());

      displayNameOf(pik);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .anySatisfy(
              message ->
                  assertThat(message)
                      .contains("display name", "'task'", "'" + PROCESS_ID + "'", "missingVar"));
      assertThat(logs.messagesAt(Level.ERROR)).noneMatch(m -> m.contains("display name"));
    }
  }

  @Test
  public void shouldTruncateLongDisplayName() {
    final var prefix = "Review order A12BH98 – ";
    // when
    final long pik =
        createInstance(
            b -> b.zeebeDisplayNameExpression("\"" + prefix + "\" + long"),
            Map.of("long", "x".repeat(300)));

    // then
    assertThat(displayNameOf(pik))
        .hasSize(256)
        .isEqualTo(prefix + "x".repeat(256 - 3 - prefix.length()) + "...");
  }

  @Test
  public void shouldNotSplitEmojiWhenTruncating() {
    // when
    final long pik =
        createInstance(
            b -> b.zeebeDisplayNameExpression("emojis"), Map.of("emojis", FAMILY.repeat(300)));

    // then
    assertThat(displayNameOf(pik)).isEqualTo(FAMILY.repeat(23) + "...");
  }

  @Test
  public void shouldKeepEmojiClusterWithinLimit() {
    // when
    final long pik =
        createInstance(
            b -> b.zeebeDisplayNameExpression("text"), Map.of("text", "Approve " + FAMILY));

    // then
    assertThat(displayNameOf(pik)).isEqualTo("Approve " + FAMILY);
  }

  @Test
  public void shouldReturnOnlyEllipsisWhenEmojiClusterExceedsLimit() {
    // given: a chain of 200 person emojis joined by zero width joiners is a single grapheme cluster
    final String longCluster = "👩‍".repeat(199) + "👩";

    // when
    final long pik =
        createInstance(b -> b.zeebeDisplayNameExpression("text"), Map.of("text", longCluster));

    // then
    assertThat(displayNameOf(pik)).isEqualTo("...");
  }

  @Test
  public void shouldTruncateLargeVariable() {
    // when
    final long pik =
        createInstance(
            b -> b.zeebeDisplayNameExpression("big"), Map.of("big", "x".repeat(512 * 1024)));

    // then
    assertThat(displayNameOf(pik)).isEqualTo("x".repeat(253) + "...");
  }

  @Test
  public void shouldTruncateLongLiteral() {
    // when
    final long pik = createInstance(b -> b.zeebeDisplayName("a".repeat(300)), Map.of());

    // then
    assertThat(displayNameOf(pik)).isEqualTo("a".repeat(253) + "...");
  }

  @Test
  public void shouldLeaveDisplayNameEmptyWhenNotDefined() {
    // when
    final long pik = createInstance(b -> {}, Map.of());

    // then
    assertThat(displayNameOf(pik)).isEmpty();
  }
}
