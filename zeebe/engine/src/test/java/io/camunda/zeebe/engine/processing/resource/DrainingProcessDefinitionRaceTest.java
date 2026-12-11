/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.resource;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.resource.ResourceDeletionRecord;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.Rule;
import org.junit.Test;

/**
 * Reproduces a race between creating an instance and deleting its process definition. Follow-up
 * commands are processed in the same batch as their command, unless the batch limit is reached; a
 * batch limit of one forces the ACTIVATE_ELEMENT of a new instance to be written to the log and
 * processed after a deletion that is already on the log.
 */
public class DrainingProcessDefinitionRaceTest {

  private static final String JOB_TYPE = "task";

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule public final EngineRule engine = EngineRule.singlePartition().maxCommandsInBatch(1);

  @Test
  public void shouldRunInstanceCreatedRightBeforeTheDefinitionIsDeleted() {
    // given - a definition with a running instance, so a deletion leaves it draining
    final var processId = helper.getBpmnProcessId();
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
                .endEvent()
                .done());
    final long runningInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();
    awaitJobCreated(runningInstanceKey);

    // when - a create and a delete are on the log back to back, so the ACTIVATE_ELEMENT of the new
    // instance is processed after the deletion
    engine.writeRecords(
        RecordToWrite.command()
            .processInstanceCreation(
                ProcessInstanceCreationIntent.CREATE,
                new ProcessInstanceCreationRecord().setProcessDefinitionKey(processDefinitionKey)),
        RecordToWrite.command()
            .resourceDeletion(
                ResourceDeletionIntent.DELETE,
                new ResourceDeletionRecord().setResourceKey(processDefinitionKey)));

    // then - the create was accepted, so the created instance runs
    final long createdInstanceKey = awaitCreatedInstance(processDefinitionKey, runningInstanceKey);
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                .withProcessInstanceKey(createdInstanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .describedAs("an instance whose creation was accepted must be activated")
        .isTrue();

    // when - the original instance completes
    engine.job().ofInstance(runningInstanceKey).withType(JOB_TYPE).complete();

    // then - the definition stays draining while the accepted instance is still running
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    RecordingExporter.processRecords()
                        .withIntent(ProcessIntent.DELETED)
                        .withProcessDefinitionKey(processDefinitionKey)
                        .exists()))
        .isFalse();

    // when - the accepted instance completes
    engine.job().ofInstance(createdInstanceKey).withType(JOB_TYPE).complete();

    // then - the drain finishes and the definition is deleted
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.DELETED)
                .withProcessDefinitionKey(processDefinitionKey)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldDeleteDefinitionAfterInstanceCancelledBeforeItsStartEventActivated() {
    // given - a message-started instance that is cancelled while its process start listener runs,
    // so its start event never activates
    final var processId = helper.getBpmnProcessId();
    final var messageName = helper.getMessageName();
    final long processDefinitionKey =
        deploy(
            Bpmn.createExecutableProcess(processId)
                .zeebeStartExecutionListener("listener")
                .startEvent()
                .message(messageName)
                .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
                .endEvent()
                .done());
    engine
        .message()
        .withName(messageName)
        .withCorrelationKey(helper.getCorrelationValue())
        .publish();
    final long instanceKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withType("listener")
            .valueFilter(job -> job.getProcessDefinitionKey() == processDefinitionKey)
            .getFirst()
            .getValue()
            .getProcessInstanceKey();
    engine.processInstance().withInstanceKey(instanceKey).cancel();

    // when
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // then - the ended instance does not keep the definition
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.DELETED)
                .withProcessDefinitionKey(processDefinitionKey)
                .exists())
        .describedAs("a definition without running instances is deleted")
        .isTrue();
  }

  private long deploy(final BpmnModelInstance process) {
    return engine
        .deployment()
        .withXmlResource(process)
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private void awaitJobCreated(final long processInstanceKey) {
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
  }

  private long awaitCreatedInstance(
      final long processDefinitionKey, final long excludedInstanceKey) {
    return RecordingExporter.processInstanceCreationRecords()
        .withIntent(ProcessInstanceCreationIntent.CREATED)
        .valueFilter(
            v ->
                v.getProcessDefinitionKey() == processDefinitionKey
                    && v.getProcessInstanceKey() != excludedInstanceKey)
        .getFirst()
        .getValue()
        .getProcessInstanceKey();
  }
}
