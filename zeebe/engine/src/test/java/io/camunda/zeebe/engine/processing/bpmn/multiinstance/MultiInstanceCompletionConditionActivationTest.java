/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_COMPLETED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_TERMINATED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Uses the default command batching of the engine: the race between the batch activation chain and
 * the batch termination chain only shows with it, because with {@code maxCommandsInBatch(1)} the
 * termination chain never catches up with the activation chain.
 */
public class MultiInstanceCompletionConditionActivationTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Test
  public void shouldCompleteBodyAndCancelAllJobsWhenCompletionConditionIsMetDuringActivation() {
    // given
    final var processId = helper.getBpmnProcessId();
    final var jobType = helper.getJobType();
    final var messageName = helper.getMessageName();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .subProcess(
                    "sub",
                    s ->
                        s.multiInstance(
                            mi ->
                                mi.zeebeInputCollectionExpression("=items")
                                    .zeebeInputElement("item")
                                    .parallel()
                                    .completionCondition("= numberOfCompletedInstances >= 1")))
                .embeddedSubProcess()
                .startEvent("sub-start")
                .exclusiveGateway("split")
                .sequenceFlowId("is-first")
                .conditionExpression("= item = 1")
                .endEvent("sub-end-first")
                .moveToLastExclusiveGateway()
                .defaultFlow()
                .parallelGateway("fork")
                .serviceTask("job", t -> t.zeebeJobType(jobType))
                .parallelGateway("join")
                .moveToNode("fork")
                .userTask("ut", u -> u.zeebeUserTask())
                .connectTo("join")
                .moveToNode("fork")
                .receiveTask("rt")
                .message(m -> m.name(messageName).zeebeCorrelationKeyExpression("string(item)"))
                .connectTo("join")
                .moveToNode("join")
                .endEvent("sub-end")
                .subProcessDone()
                .endEvent()
                .done())
        .deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", IntStream.rangeClosed(1, 30).boxed().toList())
            .create();

    // then
    final var records =
        RecordingExporter.processInstanceRecords()
            .withProcessInstanceKey(processInstanceKey)
            .limitToProcessInstanceCompleted()
            .toList();

    assertThat(keysOf(records, BpmnElementType.MULTI_INSTANCE_BODY, ELEMENT_COMPLETED)).hasSize(1);
    final var finished =
        new HashSet<>(keysOf(records, BpmnElementType.SUB_PROCESS, ELEMENT_COMPLETED));
    finished.addAll(keysOf(records, BpmnElementType.SUB_PROCESS, ELEMENT_TERMINATED));
    assertThat(keysOf(records, BpmnElementType.SUB_PROCESS, ELEMENT_ACTIVATED))
        .isNotEmpty()
        .isSubsetOf(finished);
    final var lastPosition = records.getLast().getPosition();
    assertThat(countJobs(processInstanceKey, jobType, JobIntent.CREATED, lastPosition))
        .isPositive()
        .isEqualTo(countJobs(processInstanceKey, jobType, JobIntent.CANCELED, lastPosition));
  }

  private static Set<Long> keysOf(
      final List<Record<ProcessInstanceRecordValue>> records,
      final BpmnElementType elementType,
      final ProcessInstanceIntent intent) {
    return records.stream()
        .filter(r -> r.getValue().getBpmnElementType() == elementType)
        .filter(r -> r.getIntent() == intent)
        .map(Record::getKey)
        .collect(Collectors.toSet());
  }

  private static long countJobs(
      final long processInstanceKey,
      final String jobType,
      final JobIntent intent,
      final long lastPosition) {
    return RecordingExporter.records()
        .limit(r -> r.getPosition() >= lastPosition)
        .filter(r -> r.getIntent() == intent)
        .filter(
            r ->
                r.getValue() instanceof final JobRecordValue job
                    && job.getProcessInstanceKey() == processInstanceKey
                    && jobType.equals(job.getType()))
        .count();
  }
}
