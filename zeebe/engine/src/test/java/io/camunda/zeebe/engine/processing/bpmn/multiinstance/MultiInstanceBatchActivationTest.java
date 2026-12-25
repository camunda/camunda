/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.engine.util.Records;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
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
}
