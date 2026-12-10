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

import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BufferedCommandRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.test.util.MsgPackUtil;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks that the source of the variables of an execution listener completion survives a suspend
 * request that follows the completion. The engine processes the follow-up command of the completion
 * in the same batch, so a batch of one command writes it to the log, behind the suspend request.
 * The suspended instance then buffers it until the instance resumes. The engine writes the buffered
 * command back without an identity, so its variables have none either.
 */
public final class ExecutionListenerSuspensionVariableSourceTest {

  @ClassRule
  public static final EngineRule ENGINE = EngineRule.singlePartition().maxCommandsInBatch(1);

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();
  private final String listenerType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldKeepSourceOfVariableWhenListenerCompletionIsBufferedBySuspension() {
    // given a listener completion that a suspension buffered
    final long processInstanceKey = suspendBehindListenerCompletion();
    final long taskKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("task")
            .getFirst()
            .getKey();
    final var bufferedCommand =
        RecordingExporter.records()
            .withValueType(ValueType.BUFFERED_COMMAND)
            .withIntent(BufferedCommandIntent.BUFFERED)
            .filter(
                record ->
                    ((BufferedCommandRecordValue) record.getValue()).getProcessInstanceKey()
                        == processInstanceKey)
            .getFirst();

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume();

    // then
    assertThat(((BufferedCommandRecordValue) bufferedCommand.getValue()).getIntent())
        .isEqualTo(ProcessInstanceIntent.COMPLETE_EXECUTION_LISTENER);
    final var variable =
        RecordingExporter.variableRecords(VariableIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withName("x")
            .getFirst();
    final var source = variable.getValue().getSource();
    assertThat(tuple(source.getType(), source.getElementInstanceKey(), source.getElementId()))
        .isEqualTo(tuple(VariableOperationType.EXECUTION_LISTENER_COMPLETION, taskKey, "task"));
  }

  @Test
  public void shouldWriteVariableWithoutIdentityWhenListenerCompletionIsBufferedBySuspension() {
    // given a listener completion that a suspension buffered
    final long processInstanceKey = suspendBehindListenerCompletion();

    // when another user resumes the instance
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume("resumer");

    // then the history cannot name the resumer, because the drained command has no identity
    final var variable =
        RecordingExporter.variableRecords(VariableIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withName("x")
            .getFirst();
    assertThat(variable.getAuthorizations()).doesNotContainKey(Authorization.AUTHORIZED_USERNAME);
  }

  /**
   * Suspends the instance right behind the completion of a start listener job that sets {@code x}.
   * Returns once the instance is suspended, so that the suspension has buffered the completion.
   */
  private long suspendBehindListenerCompletion() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    "task", t -> t.zeebeJobType(jobType).zeebeStartExecutionListener(listenerType))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long listenerJobKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(listenerType)
            .getFirst()
            .getKey();

    // when: the suspend request is written right behind the completion of the listener job
    ENGINE.pauseProcessing(1);
    ENGINE.writeRecords(
        RecordToWrite.commandFromRequest("listener-worker")
            .key(listenerJobKey)
            .job(
                JobIntent.COMPLETE,
                new JobRecord().setType(listenerType).setVariables(MsgPackUtil.asMsgPack("x", 1))),
        RecordToWrite.commandFromRequest("operator")
            .key(processInstanceKey)
            .processInstance(
                ProcessInstanceIntent.SUSPEND,
                new ProcessInstanceRecord().setProcessInstanceKey(processInstanceKey)));
    ENGINE.resumeProcessing(1);
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.SUSPENDED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    return processInstanceKey;
  }
}
