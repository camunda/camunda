/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.processing.processinstance.ProcessInstanceCreationHelper;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.MessageIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.deployment.ProcessMetadataValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.Rule;
import org.junit.Test;

/**
 * Reproduces a race between accepting a new instance and suspending its process definition.
 * Follow-up commands are processed in the same batch as their command, unless the batch limit is
 * reached; a batch limit of one forces the ACTIVATE_ELEMENT of a new instance to be written to the
 * log and processed after a suspension that is already on the log.
 */
public class SuspendedProcessDefinitionRaceTest {

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule public final EngineRule engine = EngineRule.singlePartition().maxCommandsInBatch(1);

  @Test
  public void shouldRunInstanceCreatedRightBeforeTheDefinitionIsSuspended() {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    final var metadata =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    final long processDefinitionKey = metadata.getProcessDefinitionKey();

    // when - a create and a suspend are on the log back to back, so the ACTIVATE_ELEMENT of the new
    // instance is processed after the suspension
    engine.writeRecords(
        RecordToWrite.command()
            .processInstanceCreation(
                ProcessInstanceCreationIntent.CREATE,
                new ProcessInstanceCreationRecord().setProcessDefinitionKey(processDefinitionKey)),
        suspendCommand(processDefinitionKey));

    // then - the create was accepted, so the created instance runs
    final long processInstanceKey =
        assertAcceptedInstanceActivated(processDefinitionKey, -1L, true);

    // when
    engine.job().ofInstance(processInstanceKey).withType(jobType).complete();

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .describedAs("the accepted instance runs to completion")
        .isTrue();

    // when - a new instance is created on the suspended version
    engine
        .processInstance()
        .ofBpmnProcessId("")
        .withProcessDefinitionKey(processDefinitionKey)
        .expectRejection()
        .create();

    // then - new instances are still rejected
    assertThat(
            RecordingExporter.processInstanceCreationRecords()
                .withIntent(ProcessInstanceCreationIntent.CREATE)
                .onlyCommandRejections()
                .getFirst())
        .satisfies(
            rejection -> {
              assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
              assertThat(rejection.getRejectionReason())
                  .isEqualTo(
                      ProcessInstanceCreationHelper.ERROR_MESSAGE_PROCESS_IS_SUSPENDED.formatted(
                          processId, metadata.getVersion(), processDefinitionKey));
            });
  }

  @Test
  public void shouldReleaseCorrelationKeyLockOfMessageStartedInstanceWhenDefinitionIsSuspended() {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    final var messageName = helper.getMessageName();
    final var correlationKey = helper.getCorrelationValue();
    final var metadata =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .message(messageName)
                .serviceTask("task", t -> t.zeebeJobType(jobType))
                .endEvent()
                .done());
    final long processDefinitionKey = metadata.getProcessDefinitionKey();

    // when - a publish and a suspend are on the log back to back, so the ACTIVATE_ELEMENT of the
    // message-started instance is processed after the suspension
    engine.writeRecords(
        RecordToWrite.command()
            .message(
                MessageIntent.PUBLISH,
                new MessageRecord()
                    .setName(messageName)
                    .setCorrelationKey(correlationKey)
                    .setTimeToLive(0L)),
        suspendCommand(processDefinitionKey));

    // then - the message was accepted, so the started instance runs
    final long processInstanceKey =
        assertAcceptedInstanceActivated(processDefinitionKey, -1L, true);

    // when
    engine.job().ofInstance(processInstanceKey).withType(jobType).complete();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).resume();
    engine
        .message()
        .withName(messageName)
        .withCorrelationKey(correlationKey)
        .withTimeToLive(0L)
        .publish();

    // then - the correlation key lock of the first instance was released, so a second instance
    // starts
    assertAcceptedInstanceActivated(processDefinitionKey, processInstanceKey, false);
  }

  private ProcessMetadataValue deploy(final BpmnModelInstance model) {
    return engine
        .deployment()
        .withXmlResource(model)
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst();
  }

  private long assertAcceptedInstanceActivated(
      final long processDefinitionKey,
      final long excludedInstanceKey,
      final boolean expectSuspensionFirst) {
    final var activateCommand =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ACTIVATE_ELEMENT)
            .onlyCommands()
            .withElementType(BpmnElementType.PROCESS)
            .withProcessDefinitionKey(processDefinitionKey)
            .filter(r -> r.getValue().getProcessInstanceKey() != excludedInstanceKey)
            .getFirst();
    final long processInstanceKey = activateCommand.getValue().getProcessInstanceKey();

    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .describedAs("an instance accepted before the suspend is activated")
        .isTrue();

    if (expectSuspensionFirst) {
      final var suspended =
          RecordingExporter.processDefinitionSuspensionRecords(
                  ProcessDefinitionSuspensionIntent.SUSPENDED)
              .withProcessDefinitionKey(processDefinitionKey)
              .getFirst();
      final var activating =
          RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
              .withProcessInstanceKey(processInstanceKey)
              .withElementType(BpmnElementType.PROCESS)
              .getFirst();
      assertThat(activating.getPosition())
          .describedAs("the instance is activated after the suspension was applied")
          .isGreaterThan(suspended.getPosition());
    }
    return processInstanceKey;
  }

  private static RecordToWrite suspendCommand(final long processDefinitionKey) {
    return RecordToWrite.command()
        .key(-1L)
        .processDefinitionSuspension(
            ProcessDefinitionSuspensionIntent.SUSPEND,
            new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(processDefinitionKey));
  }
}
