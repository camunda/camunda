/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.comment;

import static io.camunda.zeebe.protocol.record.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.engine.util.AuthorizationUtil;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.AbstractUserTaskBuilder;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;

public final class CommentCreateTest {

  private static final String PROCESS_ID = "process";
  private static final BpmnModelInstance USER_TASK_PROCESS =
      Bpmn.createExecutableProcess(PROCESS_ID)
          .startEvent()
          .userTask("task", AbstractUserTaskBuilder::zeebeUserTask)
          .endEvent()
          .done();

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Test
  public void shouldAddCommentToActiveProcessInstance() {
    // given
    engine.deployment().withXmlResource(USER_TASK_PROCESS).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    final var created =
        engine
            .comment()
            .ofProcessInstance(processInstanceKey)
            .withContent("Called the customer.")
            .create("demo");

    // then
    assertThat(created.getKey()).isPositive();
    assertThat(created.getValue())
        .hasProcessInstanceKey(processInstanceKey)
        .hasRootProcessInstanceKey(processInstanceKey)
        .hasBpmnProcessId(PROCESS_ID)
        .hasContent("Called the customer.")
        .hasCreatorId("demo")
        .hasCreatorType("USER");
    assertThat(created.getValue().getProcessDefinitionKey()).isPositive();
  }

  @Test
  public void shouldTakeCreatorFromClient() {
    // given
    engine.deployment().withXmlResource(USER_TASK_PROCESS).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    final var created =
        engine
            .comment()
            .ofProcessInstance(processInstanceKey)
            .withContent("Credit report received.")
            .create(AuthorizationUtil.getClientIdAuthInfo("credit-worker", "<default>"));

    // then
    assertThat(created.getValue()).hasCreatorId("credit-worker").hasCreatorType("CLIENT");
  }

  @Test
  public void shouldPreferUsernameOverClientId() {
    // given
    engine.deployment().withXmlResource(USER_TASK_PROCESS).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    final var created =
        engine
            .comment()
            .ofProcessInstance(processInstanceKey)
            .withContent("Looks good.")
            .create(
                AuthInfo.ofClaims(
                    Map.of(
                        Authorization.AUTHORIZED_USERNAME, "demo",
                        Authorization.AUTHORIZED_CLIENT_ID, "tasklist")));

    // then
    assertThat(created.getValue()).hasCreatorId("demo").hasCreatorType("USER");
  }

  @Test
  public void shouldRejectWhenProcessInstanceNotFound() {
    // when
    final var rejection =
        engine
            .comment()
            .ofProcessInstance(123_456_789L)
            .withContent("Hello")
            .expectRejection()
            .create();

    // then
    assertThat(rejection)
        .hasRejectionType(RejectionType.NOT_FOUND)
        .hasRejectionReason(
            "Expected to add a comment to process instance with key '123456789', but no such process instance was found");
  }

  @Test
  public void shouldRejectWhenKeyIsNotAProcessInstance() {
    // given
    engine.deployment().withXmlResource(USER_TASK_PROCESS).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    final long taskElementInstanceKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.USER_TASK)
            .getFirst()
            .getKey();

    // when
    final var rejection =
        engine
            .comment()
            .ofProcessInstance(taskElementInstanceKey)
            .withContent("Hello")
            .expectRejection()
            .create();

    // then
    assertThat(rejection).hasRejectionType(RejectionType.NOT_FOUND);
  }

  @Test
  public void shouldRejectWhenProcessInstanceCompleted() {
    // given
    engine
        .deployment()
        .withXmlResource(Bpmn.createExecutableProcess(PROCESS_ID).startEvent().endEvent().done())
        .deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withRecordKey(processInstanceKey)
        .await();

    // when
    final var rejection =
        engine
            .comment()
            .ofProcessInstance(processInstanceKey)
            .withContent("Too late")
            .expectRejection()
            .create();

    // then
    assertThat(rejection).hasRejectionType(RejectionType.NOT_FOUND);
  }

  @Test
  public void shouldRejectBlankContent() {
    // given
    engine.deployment().withXmlResource(USER_TASK_PROCESS).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    final var rejection =
        engine
            .comment()
            .ofProcessInstance(processInstanceKey)
            .withContent("  \n ")
            .expectRejection()
            .create();

    // then
    assertThat(rejection)
        .hasRejectionType(RejectionType.INVALID_ARGUMENT)
        .hasRejectionReason(
            "Expected to add a comment to process instance with key '%d', but the content is empty"
                .formatted(processInstanceKey));
  }

  @Test
  public void shouldRejectTooLongContent() {
    // given
    engine.deployment().withXmlResource(USER_TASK_PROCESS).deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();

    // when
    final var rejection =
        engine
            .comment()
            .ofProcessInstance(processInstanceKey)
            .withContent("a".repeat(CommentCreateProcessor.MAX_CONTENT_LENGTH + 1))
            .expectRejection()
            .create();

    // then
    assertThat(rejection).hasRejectionType(RejectionType.INVALID_ARGUMENT);
  }
}
