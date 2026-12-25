/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.executionlimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class ExecutionLimitBodyAdmissionTest {
  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Parameterized.Parameter public boolean emptyCollection;

  @Parameterized.Parameters(name = "emptyCollection={0}")
  public static Object[] collections() {
    return new Object[] {true, false};
  }

  @Test
  public void shouldStopARepeatedBodyRegardlessOfWhetherItCreatesChildren() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var task = "loop";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway("join")
                .serviceTask(
                    task,
                    builder ->
                        builder
                            .zeebeJobType(processId)
                            .zeebeMaxActivations(1)
                            .multiInstance(
                                loop ->
                                    loop.zeebeInputCollectionExpression(
                                        emptyCollection ? "[]" : "[1]")))
                .connectTo("join")
                .done())
        .deploy();

    // when
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    if (!emptyCollection) {
      ENGINE.job().ofInstance(instance).withType(processId).complete();
    }

    // then
    final var secondBody =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(instance)
            .withElementId(task)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .skip(1)
            .getFirst();
    final var outcome =
        RecordingExporter.records()
            .filter(
                record ->
                    (record.getIntent() == IncidentIntent.CREATED
                            && record.getValue() instanceof final IncidentRecordValue incident
                            && incident.getElementInstanceKey() == secondBody.getKey())
                        || (record.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATED
                            && record.getValue() instanceof ProcessInstanceRecordValue
                            && record.getKey() == secondBody.getKey()))
            .getFirst();
    assertThat(outcome.getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident ->
                assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED));
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }
}
