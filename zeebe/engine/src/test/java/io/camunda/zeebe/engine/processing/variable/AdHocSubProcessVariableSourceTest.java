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
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.AdHocSubProcessBuilder;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResult;
import io.camunda.zeebe.protocol.impl.record.value.job.JobResultActivateElement;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.JobBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.agrona.concurrent.UnsafeBuffer;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that activate the activities of an ad-hoc sub-process. A
 * client decides the value of its variables, so their source names the activation and the ad-hoc
 * sub-process that it addresses. The engine writes the same command for the job result of an ad-hoc
 * sub-process. Those variables, and the job variables merged into the ad-hoc sub-process, name the
 * job completion instead.
 */
public final class AdHocSubProcessVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String AD_HOC_SUB_PROCESS_ID = "ad-hoc";

  /**
   * A client that sends the command with request metadata, as the gateway does. A command without
   * it, like the plain {@code activate()} of the test client, counts as the engine's own.
   */
  private static final String CLIENT = "test-user";

  /** A job worker that completes the job of an ad-hoc sub-process, with request metadata. */
  private static final String WORKER = "test-worker";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String taskJobType = Strings.newRandomValidBpmnId();
  private final String adHocJobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceActivationVariablesFromAdHocSubProcessActivation() {
    // given
    deployProcess(
        adHocSubProcess -> adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)));
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long adHocSubProcessInstanceKey = adHocSubProcessInstanceKey(processInstanceKey);

    // when
    ENGINE
        .adHocSubProcessActivity()
        .withAdHocSubProcessInstanceKey(adHocSubProcessInstanceKey)
        .withElementIdAndVariables("A", Map.of("x", 1))
        .activate(CLIENT);

    // then
    final var variable = createdVariable(processInstanceKey, "x");
    assertThat(variable.getValue().getScopeKey())
        .isEqualTo(innerInstanceKeyOf(processInstanceKey, "A"));
    assertThat(sourceOf(variable)).isEqualTo(activationSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldSourceVariablesOfEveryElementOfOneActivation() {
    // given
    deployProcess(
        adHocSubProcess -> {
          adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType));
          adHocSubProcess.serviceTask("B", t -> t.zeebeJobType(taskJobType));
        });
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long adHocSubProcessInstanceKey = adHocSubProcessInstanceKey(processInstanceKey);

    // when
    ENGINE
        .adHocSubProcessActivity()
        .withAdHocSubProcessInstanceKey(adHocSubProcessInstanceKey)
        .withElementIdAndVariables("A", Map.of("x", 1))
        .withElementIdAndVariables("B", Map.of("y", 2))
        .activate(CLIENT);

    // then
    final var x = createdVariable(processInstanceKey, "x");
    final var y = createdVariable(processInstanceKey, "y");
    assertThat(sourceOf(x)).isEqualTo(activationSource(adHocSubProcessInstanceKey));
    assertThat(sourceOf(y)).isEqualTo(activationSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldSourceActivationVariablesFromActivatedAdHocSubProcessInstance() {
    // given a multi-instance ad-hoc sub-process
    deployProcess(
        adHocSubProcess -> {
          adHocSubProcess.multiInstance(
              mi -> mi.zeebeInputCollectionExpression("[1,2,3]").zeebeInputElement("item"));
          adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType));
        });
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long adHocSubProcessInstanceKey = adHocSubProcessInstanceKey(processInstanceKey);

    // when
    ENGINE
        .adHocSubProcessActivity()
        .withAdHocSubProcessInstanceKey(adHocSubProcessInstanceKey)
        .withElementIdAndVariables("A", Map.of("x", 1))
        .activate(CLIENT);

    // then the activated ad-hoc sub-process instance causes the variable
    final var variable = createdVariable(processInstanceKey, "x");
    assertThat(sourceOf(variable)).isEqualTo(activationSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldNotSourceOutputElementVariableFromActivation() {
    // given an ad-hoc sub-process with an output element, which the engine sets to nil on every
    // inner instance
    deployProcess(
        adHocSubProcess -> {
          adHocSubProcess.zeebeOutputCollection("results").zeebeOutputElementExpression("result");
          adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType));
        });
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long adHocSubProcessInstanceKey = adHocSubProcessInstanceKey(processInstanceKey);

    // when
    ENGINE
        .adHocSubProcessActivity()
        .withAdHocSubProcessInstanceKey(adHocSubProcessInstanceKey)
        .withElementIdAndVariables("A", Map.of("x", 1))
        .activate(CLIENT);

    // then the variable of the activation names the activation, and the output element names
    // the ad-hoc sub-process as the engine's own write
    assertThat(sourceOf(createdVariable(processInstanceKey, "x")))
        .isEqualTo(activationSource(adHocSubProcessInstanceKey));
    assertThat(sourceOf(createdVariable(processInstanceKey, "result")))
        .isEqualTo(outputElementSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldWriteActivationVariablesUnderRequesterIdentity() {
    // given
    deployProcess(
        adHocSubProcess -> adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)));
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE
        .adHocSubProcessActivity()
        .withAdHocSubProcessInstanceKey(adHocSubProcessInstanceKey(processInstanceKey))
        .withElementIdAndVariables("A", Map.of("x", 1))
        .activate("alice");

    // then
    assertThat(createdVariable(processInstanceKey, "x").getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, "alice");
  }

  @Test
  public void shouldSourceVariablesThatJobResultActivatesFromJobCompletion() {
    // given an ad-hoc sub-process that a job drives
    deployJobDrivenProcess(
        adHocSubProcess -> adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)));
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    final long adHocSubProcessInstanceKey = adHocSubProcessInstanceKey(processInstanceKey);

    // when a worker completes the job with a result that activates an element with variables, as
    // a gateway command with request metadata
    final var jobKey = activateAdHocJob().getJobKeys().getFirst();
    ENGINE
        .job()
        .withKey(jobKey)
        .withResult(jobResultActivating("A", Map.of("x", 1)))
        .complete(WORKER);

    // then the variable names the job completion of the ad-hoc sub-process
    final var variable = createdVariable(processInstanceKey, "x");
    assertThat(variable.getValue().getScopeKey())
        .isEqualTo(innerInstanceKeyOf(processInstanceKey, "A"));
    assertThat(sourceOf(variable)).isEqualTo(jobCompletionSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldSourceVariablesThatJobResultActivatesFromActivatedAdHocSubProcessInstance() {
    // given a multi-instance ad-hoc sub-process that a job drives
    deployJobDrivenProcess(
        adHocSubProcess -> {
          adHocSubProcess.multiInstance(
              mi -> mi.zeebeInputCollectionExpression("[1,2,3]").zeebeInputElement("item"));
          adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType));
        });
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when the job of one inner instance activates an element with variables
    final var jobs = activateAdHocJob();
    final long adHocSubProcessInstanceKey = jobs.getJobs().getFirst().getElementInstanceKey();
    ENGINE
        .job()
        .withKey(jobs.getJobKeys().getFirst())
        .withResult(jobResultActivating("A", Map.of("x", 1)))
        .complete();

    // then the inner instance that the job belongs to causes the variable
    final var variable = createdVariable(processInstanceKey, "x");
    assertThat(sourceOf(variable)).isEqualTo(jobCompletionSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldWriteVariablesThatJobResultActivatesUnderWorkerIdentity() {
    // given
    deployJobDrivenProcess(
        adHocSubProcess -> adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)));
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    final var jobKey = activateAdHocJob().getJobKeys().getFirst();
    ENGINE
        .job()
        .withKey(jobKey)
        .withResult(jobResultActivating("A", Map.of("x", 1)))
        .complete(WORKER);

    // then the actor of the history can name the worker
    assertThat(createdVariable(processInstanceKey, "x").getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, WORKER);
  }

  @Test
  public void shouldSourceMergedJobVariablesFromJobCompletion() {
    // given an ad-hoc sub-process that a job drives, and a variable that exists already
    deployJobDrivenProcess(
        adHocSubProcess -> adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)));
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("existing", 1).create();
    final long adHocSubProcessInstanceKey = adHocSubProcessInstanceKey(processInstanceKey);

    // when the job completes with a new and an existing variable
    final var jobKey = activateAdHocJob().getJobKeys().getFirst();
    ENGINE
        .job()
        .withKey(jobKey)
        .withVariables(Map.of("created", 1, "existing", 2))
        .withResult(new JobResult())
        .complete();

    // then both name the job completion and the ad-hoc sub-process
    assertThat(sourceOf(createdVariable(processInstanceKey, "created")))
        .isEqualTo(jobCompletionSource(adHocSubProcessInstanceKey));
    assertThat(sourceOf(updatedVariable(processInstanceKey, "existing")))
        .isEqualTo(jobCompletionSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldSourceMergedJobVariablesFromActivatedAdHocSubProcessInstance() {
    // given a multi-instance ad-hoc sub-process that a job drives
    deployJobDrivenProcess(
        adHocSubProcess -> {
          adHocSubProcess.multiInstance(
              mi -> mi.zeebeInputCollectionExpression("[1,2,3]").zeebeInputElement("item"));
          adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType));
        });
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when the job of one inner instance completes with a variable
    final var jobs = activateAdHocJob();
    final long adHocSubProcessInstanceKey = jobs.getJobs().getFirst().getElementInstanceKey();
    ENGINE
        .job()
        .withKey(jobs.getJobKeys().getFirst())
        .withVariable("x", 1)
        .withResult(new JobResult())
        .complete();

    // then the inner instance that the job belongs to causes the variable
    assertThat(sourceOf(createdVariable(processInstanceKey, "x")))
        .isEqualTo(jobCompletionSource(adHocSubProcessInstanceKey));
  }

  @Test
  public void shouldWriteMergedJobVariablesUnderWorkerIdentity() {
    // given
    deployJobDrivenProcess(
        adHocSubProcess -> adHocSubProcess.serviceTask("A", t -> t.zeebeJobType(taskJobType)));
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    final var jobKey = activateAdHocJob().getJobKeys().getFirst();
    ENGINE.job().withKey(jobKey).withVariable("x", 1).withResult(new JobResult()).complete(WORKER);

    // then the actor of the history can name the worker
    assertThat(createdVariable(processInstanceKey, "x").getAuthorizations())
        .containsEntry(Authorization.AUTHORIZED_USERNAME, WORKER);
  }

  private void deployProcess(final Consumer<AdHocSubProcessBuilder> modifier) {
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess(AD_HOC_SUB_PROCESS_ID, modifier)
                .endEvent()
                .done())
        .deploy();
  }

  private void deployJobDrivenProcess(final Consumer<AdHocSubProcessBuilder> modifier) {
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess(AD_HOC_SUB_PROCESS_ID, modifier)
                .zeebeJobType(adHocJobType)
                .endEvent()
                .done())
        .deploy();
  }

  private JobBatchRecordValue activateAdHocJob() {
    return ENGINE.jobs().withType(adHocJobType).activate().getValue();
  }

  private static JobResult jobResultActivating(
      final String elementId, final Map<String, Object> variables) {
    return new JobResult()
        .setActivateElements(
            List.of(
                new JobResultActivateElement()
                    .setElementId(elementId)
                    .setVariables(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(variables)))))
        .setCompletionConditionFulfilled(false)
        .setCancelRemainingInstances(false);
  }

  private static long adHocSubProcessInstanceKey(final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.AD_HOC_SUB_PROCESS)
        .getFirst()
        .getKey();
  }

  private static long innerInstanceKeyOf(final long processInstanceKey, final String elementId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(elementId)
        .getFirst()
        .getValue()
        .getFlowScopeKey();
  }

  private static Record<VariableRecordValue> createdVariable(
      final long processInstanceKey, final String name) {
    return variable(VariableIntent.CREATED, processInstanceKey, name);
  }

  private static Record<VariableRecordValue> updatedVariable(
      final long processInstanceKey, final String name) {
    return variable(VariableIntent.UPDATED, processInstanceKey, name);
  }

  private static Record<VariableRecordValue> variable(
      final VariableIntent intent, final long processInstanceKey, final String name) {
    return RecordingExporter.variableRecords(intent)
        .withProcessInstanceKey(processInstanceKey)
        .withName(name)
        .getFirst();
  }

  private static Tuple activationSource(final long adHocSubProcessInstanceKey) {
    return tuple(
        VariableOperationType.AD_HOC_SUB_PROCESS_ACTIVATION,
        adHocSubProcessInstanceKey,
        AD_HOC_SUB_PROCESS_ID);
  }

  private static Tuple outputElementSource(final long adHocSubProcessInstanceKey) {
    return tuple(
        VariableOperationType.AD_HOC_SUB_PROCESS_OUTPUT_ELEMENT,
        adHocSubProcessInstanceKey,
        AD_HOC_SUB_PROCESS_ID);
  }

  private static Tuple jobCompletionSource(final long adHocSubProcessInstanceKey) {
    return tuple(
        VariableOperationType.JOB_COMPLETION, adHocSubProcessInstanceKey, AD_HOC_SUB_PROCESS_ID);
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
