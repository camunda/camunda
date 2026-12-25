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
import io.camunda.zeebe.model.bpmn.builder.MultiInstanceLoopCharacteristicsBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class ExecutionLimitChildAdmissionTest {
  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  @Parameterized.Parameter public boolean sequential;

  @Parameterized.Parameters(name = "sequential={0}")
  public static Object[] modes() {
    return new Object[] {true, false};
  }

  @Test
  public void shouldHoldRemainingChildrenUntilTheIncidentIsResolved() {
    assertBodyRecovers(false);
  }

  @Test
  public void shouldContinueTheBodyWhenModificationSkipsTheBlockedChild() {
    assertBodyRecovers(true);
  }

  @Test
  public void shouldCountChildrenAcrossSuccessiveBodiesOfTheSameActivity() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var childId = "limited";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway("join")
                .serviceTask(
                    childId,
                    task ->
                        task.zeebeJobType(processId)
                            .zeebeMaxActivations(2)
                            .multiInstance(loop -> configureLoop(loop, "[1,2]")))
                .connectTo("join")
                .done())
        .deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    for (int i = 0; i < 2; i++) {
      ENGINE.job().withKey(jobKey(instance, i)).complete();
    }

    // then
    final var secondBody =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(instance)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .skip(1)
            .getFirst();
    final var thirdChild = childActivation(instance, childId, 2);
    assertThat(thirdChild.getValue().getFlowScopeKey()).isEqualTo(secondBody.getKey());
    assertThat(admissionOutcome(thirdChild.getKey()).getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident -> {
              assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED);
              assertThat(incident.getErrorMessage()).contains("this is activation 3");
            });
    ENGINE.processInstance().withInstanceKey(instance).cancel();
  }

  private void assertBodyRecovers(final boolean skipBlockedChild) {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var childId = "limited";
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    childId,
                    task ->
                        task.zeebeJobType(processId)
                            .zeebeMaxActivations(2)
                            .zeebeRetryActivations(3)
                            .multiInstance(loop -> configureLoop(loop, "[1,2,3,4,5]")))
                .endEvent()
                .done())
        .deploy();
    final long instance = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    for (int i = 0; i < 2; i++) {
      ENGINE.job().withKey(jobKey(instance, i)).complete();
    }

    final long blockedChild = childActivation(instance, childId, 2).getKey();
    final var outcome = admissionOutcome(blockedChild);
    assertThat(outcome.getValue())
        .isInstanceOfSatisfying(
            IncidentRecordValue.class,
            incident ->
                assertThat(incident.getErrorType()).isEqualTo(ErrorType.EXECUTION_LIMIT_EXCEEDED));

    // when
    if (skipBlockedChild) {
      ENGINE
          .processInstance()
          .withInstanceKey(instance)
          .modification()
          .terminateElement(blockedChild)
          .modify();
    } else {
      ENGINE.incident().ofInstance(instance).withKey(outcome.getKey()).resolve();
    }
    final var resolved =
        RecordingExporter.incidentRecords(IncidentIntent.RESOLVED)
            .withRecordKey(outcome.getKey())
            .getFirst();
    final int expectedJobs = skipBlockedChild ? 4 : 5;
    for (int i = 2; i < expectedJobs; i++) {
      ENGINE.job().withKey(jobKey(instance, i)).complete();
    }

    // then
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() == resolved.getPosition())
                .processInstanceRecords()
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATING)
                .withProcessInstanceKey(instance)
                .withElementId(childId)
                .withElementType(BpmnElementType.SERVICE_TASK))
        .hasSize(3);
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(instance)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATING)
                .withElementId(childId)
                .withElementType(BpmnElementType.SERVICE_TASK))
        .hasSize(5);
  }

  private void configureLoop(
      final MultiInstanceLoopCharacteristicsBuilder loop, final String collection) {
    loop.zeebeInputCollectionExpression(collection);
    if (sequential) {
      loop.sequential();
    } else {
      loop.parallel();
    }
  }

  private static Record<ProcessInstanceRecordValue> childActivation(
      final long instance, final String elementId, final int index) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withProcessInstanceKey(instance)
        .withElementId(elementId)
        .withElementType(BpmnElementType.SERVICE_TASK)
        .skip(index)
        .getFirst();
  }

  private static Record<?> admissionOutcome(final long childKey) {
    return RecordingExporter.records()
        .filter(
            record ->
                (record.getIntent() == IncidentIntent.CREATED
                        && record.getValue() instanceof final IncidentRecordValue incident
                        && incident.getElementInstanceKey() == childKey)
                    || (record.getIntent() == JobIntent.CREATED
                        && record.getValue() instanceof final JobRecordValue job
                        && job.getElementInstanceKey() == childKey))
        .getFirst();
  }

  private static long jobKey(final long instance, final int index) {
    return RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(instance)
        .skip(index)
        .getFirst()
        .getKey();
  }
}
