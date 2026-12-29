/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import static io.camunda.zeebe.engine.processing.processinstance.migration.MigrationTestUtil.extractProcessDefinitionKeyByProcessId;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.engine.util.Records;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationMappingInstruction;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceMigrationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceMigrationIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import org.junit.ClassRule;
import org.junit.Test;

public class MultiInstanceBatchActivationTest {
  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Test
  public void shouldNotCreateAnExtraChildWhenABatchIndexIsStale() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var task = "multiInstanceTask";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    task,
                    t ->
                        t.zeebeJobType(processId)
                            .multiInstance(
                                mi -> mi.parallel().zeebeInputCollectionExpression("[1,2]")))
                .endEvent()
                .done())
        .deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final var jobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .limit(2)
            .toList();
    final var firstChild =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withRecordKey(jobs.getFirst().getValue().getElementInstanceKey())
            .getFirst();
    final var child = firstChild.getValue();
    final long batchKey = jobs.getLast().getKey();

    // when
    ENGINE.writeRecords(
        RecordToWrite.command()
            .key(batchKey)
            .processInstanceBatch(
                ProcessInstanceBatchIntent.ACTIVATE,
                Records.processInstanceBatch(instance, child.getFlowScopeKey())
                    .setProcessDefinitionKey(child.getProcessDefinitionKey())
                    .setIndex(1)));
    RecordingExporter.processInstanceBatchRecords(ProcessInstanceBatchIntent.ACTIVATED)
        .withRecordKey(batchKey)
        .await();
    final var completed = ENGINE.job().withKey(jobs.getFirst().getKey()).complete();

    // then
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == completed.getPosition())
                .processInstanceRecords()
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATING)
                .withProcessInstanceKey(instance)
                .withElementType(BpmnElementType.SERVICE_TASK))
        .extracting(Record::getKey)
        .containsExactlyElementsOf(
            jobs.stream().map(r -> r.getValue().getElementInstanceKey()).toList());
  }

  @Test
  public void shouldRejectMigrationWhileAReplayedReservationHasAQueuedChild() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var targetId = Strings.newRandomValidBpmnId();
    final var deployment =
        ENGINE
            .deployment()
            .withXmlResource(
                Bpmn.createExecutableProcess(processId)
                    .startEvent()
                    .serviceTask("wait", t -> t.zeebeJobType("wait"))
                    .sequenceFlowId("to-body")
                    .serviceTask("source", t -> t.zeebeJobType("source"))
                    .multiInstance(mi -> mi.parallel().zeebeInputCollectionExpression("[1,2]"))
                    .endEvent()
                    .done())
            .withXmlResource(
                Bpmn.createExecutableProcess(targetId)
                    .startEvent()
                    .serviceTask("target", t -> t.zeebeJobType("target"))
                    .multiInstance(mi -> mi.parallel().zeebeInputCollectionExpression("[1,2]"))
                    .endEvent()
                    .done())
            .deploy();
    final long targetDefinitionKey = extractProcessDefinitionKeyByProcessId(deployment, targetId);
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final var job =
        RecordingExporter.jobRecords(JobIntent.CREATED).withProcessInstanceKey(instance).getFirst();
    final var wait =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withRecordKey(job.getValue().getElementInstanceKey())
            .getFirst();
    final long definitionKey = wait.getValue().getProcessDefinitionKey();
    final long bodyKey = job.getKey() + 10_000;
    final long childKey = bodyKey + 1;
    final var flow =
        Records.processInstance(instance, processId)
            .setProcessDefinitionKey(definitionKey)
            .setFlowScopeKey(instance)
            .setBpmnElementType(BpmnElementType.SEQUENCE_FLOW)
            .setElementId("to-body");
    final var body = new ProcessInstanceRecord();
    body.wrap(flow);
    body.setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY).setElementId("source");
    final var child = new ProcessInstanceRecord();
    child.wrap(body);
    child.setBpmnElementType(BpmnElementType.SERVICE_TASK).setFlowScopeKey(bodyKey);
    final var batch =
        Records.processInstanceBatch(instance, bodyKey)
            .setProcessDefinitionKey(definitionKey)
            .setIndex(2);

    // when
    ENGINE.stop();
    RecordingExporter.reset();
    ENGINE.writeRecords(
        RecordToWrite.event().key(job.getKey()).job(JobIntent.COMPLETED, job.getValue()),
        instanceEvent(wait.getKey(), ProcessInstanceIntent.ELEMENT_COMPLETING, wait.getValue()),
        instanceEvent(wait.getKey(), ProcessInstanceIntent.ELEMENT_COMPLETED, wait.getValue()),
        instanceEvent(-1L, ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN, flow),
        instanceEvent(bodyKey, ProcessInstanceIntent.ELEMENT_ACTIVATING, body),
        instanceEvent(bodyKey, ProcessInstanceIntent.ELEMENT_ACTIVATED, body),
        RecordToWrite.event()
            .key(childKey)
            .processInstanceBatch(ProcessInstanceBatchIntent.CHILD_ACTIVATION_RESERVED, batch),
        RecordToWrite.command()
            .migration(
                new ProcessInstanceMigrationRecord()
                    .setProcessInstanceKey(instance)
                    .setTargetProcessDefinitionKey(targetDefinitionKey)
                    .addMappingInstruction(
                        new ProcessInstanceMigrationMappingInstruction()
                            .setSourceElementId("source")
                            .setTargetElementId("target"))),
        RecordToWrite.command()
            .key(childKey)
            .causedBy(6)
            .processInstance(ProcessInstanceIntent.ACTIVATE_ELEMENT, child),
        RecordToWrite.command()
            .key(bodyKey)
            .causedBy(6)
            .processInstanceBatch(
                ProcessInstanceBatchIntent.ACTIVATE,
                Records.processInstanceBatch(instance, bodyKey)
                    .setProcessDefinitionKey(definitionKey)
                    .setIndex(1)));
    ENGINE.start();

    // then
    final var migration =
        RecordingExporter.processInstanceMigrationRecords()
            .withProcessInstanceKey(instance)
            .filter(
                r ->
                    r.getIntent() == ProcessInstanceMigrationIntent.MIGRATED
                        || r.getRecordType() == RecordType.COMMAND_REJECTION)
            .getFirst();
    assertThat(migration.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(migration.getRejectionReason()).contains("concurrent command");
    final var jobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(instance)
            .withType("source")
            .limit(2)
            .toList();
    assertThat(jobs)
        .extracting(Record::getValue)
        .extracting(JobRecordValue::getProcessDefinitionKey)
        .containsOnly(definitionKey);
    for (final var childJob : jobs) {
      ENGINE.job().withKey(childJob.getKey()).complete();
    }
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withRecordKey(instance)
        .await();
  }

  private static RecordToWrite instanceEvent(
      final long key, final ProcessInstanceIntent intent, final ProcessInstanceRecordValue value) {
    return RecordToWrite.event().key(key).processInstance(intent, value);
  }
}
