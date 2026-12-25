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
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResult;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResultActivateElement;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AdHocSubProcessInstructionIntent;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BufferedCommandRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks that the source of the variables that the job result of an ad-hoc sub-process activates
 * survives a suspend request that follows the job completion. The engine processes the follow-up
 * {@code ACTIVATE} command of the completion in the same batch, so a batch of one command writes it
 * to the log, behind the suspend request. The suspended instance then buffers it until the instance
 * resumes.
 */
public final class AdHocSubProcessSuspensionVariableSourceTest {

  @ClassRule
  public static final EngineRule ENGINE = EngineRule.singlePartition().maxCommandsInBatch(1);

  private static final String AD_HOC_SUB_PROCESS_ID = "ad-hoc";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String taskJobType = Strings.newRandomValidBpmnId();
  private final String adHocJobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldKeepSourceOfVariableWhenJobResultActivationIsBufferedBySuspension() {
    // given an ad-hoc sub-process that a job drives
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess(
                    AD_HOC_SUB_PROCESS_ID,
                    adHocSubProcess ->
                        adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)))
                .zeebeJobType(adHocJobType)
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final var job =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(adHocJobType)
            .getFirst();
    final long jobKey = job.getKey();
    final long adHocSubProcessInstanceKey = job.getValue().getElementInstanceKey();

    // when: the suspend request is written right behind the completion of the job, which has a
    // result that activates an element with a variable
    ENGINE.pauseProcessing(1);
    ENGINE.writeRecords(
        RecordToWrite.commandFromRequest("job-worker")
            .key(jobKey)
            .job(
                JobIntent.COMPLETE,
                new JobRecord().setType(adHocJobType).setResult(jobResultActivating("A", "x", 1))),
        RecordToWrite.commandFromRequest("operator")
            .key(processInstanceKey)
            .processInstance(
                ProcessInstanceIntent.SUSPEND,
                new ProcessInstanceRecord().setProcessInstanceKey(processInstanceKey)));
    ENGINE.resumeProcessing(1);
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.SUSPENDED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    final var bufferedCommand =
        RecordingExporter.records()
            .withValueType(ValueType.BUFFERED_COMMAND)
            .withIntent(BufferedCommandIntent.BUFFERED)
            .filter(
                record ->
                    ((BufferedCommandRecordValue) record.getValue()).getProcessInstanceKey()
                        == processInstanceKey)
            .getFirst();
    ENGINE.processInstance().withInstanceKey(processInstanceKey).resume();

    // then the variable still names the job completion, not a client's activation
    assertThat(((BufferedCommandRecordValue) bufferedCommand.getValue()).getIntent())
        .isEqualTo(AdHocSubProcessInstructionIntent.ACTIVATE);
    final var variable =
        RecordingExporter.variableRecords(VariableIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withName("x")
            .getFirst();
    final var source = variable.getValue().getSource();
    assertThat(tuple(source.getType(), source.getElementInstanceKey(), source.getElementId()))
        .isEqualTo(
            tuple(
                VariableOperationType.JOB_COMPLETION,
                adHocSubProcessInstanceKey,
                AD_HOC_SUB_PROCESS_ID));
  }

  private static JobResult jobResultActivating(
      final String elementId, final String variableName, final Object variableValue) {
    final var variables = Map.of(variableName, variableValue);
    return new JobResult()
        .setActivateElements(
            List.of(
                new JobResultActivateElement()
                    .setElementId(elementId)
                    .setVariables(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(variables)))))
        .setCompletionConditionFulfilled(false)
        .setCancelRemainingInstances(false);
  }
}
