/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Verifies that the case ends in the same processing step as its root process instance: {@code
 * CASE.COMPLETED} when the process instance completes, {@code CASE.TERMINATED} when it terminates.
 */
public final class CaseEndTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String TITLE_VARIABLE = "loanTitle";

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  // ---------------------------------------------------------------------------------------------
  // Completion
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldCompleteCaseWhenProcessInstanceCompletes() {
    // given
    final var processId = deploy(process -> process);
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.COMPLETED,
        CaseLifecycleState.COMPLETED,
        ProcessInstanceIntent.ELEMENT_COMPLETED);
  }

  @Test
  public void shouldCompleteCaseWhenTerminateEndEventEndsProcessInstance() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var process = Bpmn.createExecutableProcess(processId).zeebeCase("=" + TITLE_VARIABLE);
    final var fork = process.startEvent().parallelGateway("fork");
    fork.serviceTask("wait", task -> task.zeebeJobType(processId))
        .endEvent("terminate", end -> end.terminate());
    fork.moveToNode("fork")
        .serviceTask("other", task -> task.zeebeJobType(processId + "-other"))
        .endEvent();
    ENGINE.deployment().withXmlResource(process.done()).deploy();
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.COMPLETED,
        CaseLifecycleState.COMPLETED,
        ProcessInstanceIntent.ELEMENT_COMPLETED);
  }

  @Test
  public void shouldCompleteCaseWhenAlternativeStageCompletes() {
    // given
    final var signalName = Strings.newRandomValidBpmnId();
    final var processId =
        deploy(
            process -> {
              process.eventSubProcess(
                  "alternative",
                  stage ->
                      stage
                          .zeebeStage(true)
                          .startEvent()
                          .interrupting(true)
                          .signal(signalName)
                          .endEvent());
              return process;
            });
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE.signal().withSignalName(signalName).broadcast();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.COMPLETED,
        CaseLifecycleState.COMPLETED,
        ProcessInstanceIntent.ELEMENT_COMPLETED);
  }

  // ---------------------------------------------------------------------------------------------
  // Termination
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldTerminateCaseWhenProcessInstanceIsCanceled() {
    // given
    final var processId = deploy(process -> process);
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.TERMINATED,
        CaseLifecycleState.TERMINATED,
        ProcessInstanceIntent.ELEMENT_TERMINATED);
  }

  @Test
  public void shouldTerminateCaseWhenProcessInstanceWithCancelExecutionListenerIsCanceled() {
    // given
    final var listenerType = Strings.newRandomValidBpmnId();
    final var processId = deploy(process -> process.zeebeCancelExecutionListener(listenerType));
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).expectTerminating().cancel();
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.TERMINATED,
        CaseLifecycleState.TERMINATED,
        ProcessInstanceIntent.ELEMENT_TERMINATED);
  }

  @Test
  public void shouldTerminateCaseWhenModificationTerminatesProcessInstance() {
    // given
    final var processId = deploy(process -> process);
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElements("wait")
        .modify();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.TERMINATED,
        CaseLifecycleState.TERMINATED,
        ProcessInstanceIntent.ELEMENT_TERMINATED);
  }

  @Test
  public void
      shouldTerminateCaseWhenModificationTerminatesProcessInstanceWithCancelExecutionListener() {
    // given
    final var listenerType = Strings.newRandomValidBpmnId();
    final var processId = deploy(process -> process.zeebeCancelExecutionListener(listenerType));
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);

    // when
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElements("wait")
        .modify();
    ENGINE.job().ofInstance(processInstanceKey).withType(listenerType).complete();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.TERMINATED,
        CaseLifecycleState.TERMINATED,
        ProcessInstanceIntent.ELEMENT_TERMINATED);
  }

  @Test
  public void shouldTerminateCaseWhenSuspendedProcessInstanceIsCanceled() {
    // given
    final var processId = deploy(process -> process);
    final long processInstanceKey = createInstance(processId);
    final var created = awaitCaseCreated(processInstanceKey);
    ENGINE.processInstance().withInstanceKey(processInstanceKey).suspend();

    // when
    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertCaseEnded(
        created,
        processInstanceKey,
        CaseIntent.TERMINATED,
        CaseLifecycleState.TERMINATED,
        ProcessInstanceIntent.ELEMENT_TERMINATED);
  }

  // ---------------------------------------------------------------------------------------------
  // Event content
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldCarryTheStoredCaseWhenItEnds() {
    // given
    final var processId = deploy(process -> process);
    final var businessId = Strings.newRandomValidBpmnId();
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "Loan for ACME")
            .create();
    final var created = awaitCaseCreated(processInstanceKey);
    ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .businessIdAssignment()
        .withBusinessId(businessId)
        .assign();
    RecordingExporter.caseRecords(CaseIntent.BUSINESS_ID_ASSIGNED)
        .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
        .await();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();

    // then
    final var ended = awaitCaseEnd(processInstanceKey, CaseIntent.COMPLETED);
    assertThat(created.getValue().getBusinessId()).isEmpty();
    assertThat(ended.getValue().getTitle()).isEqualTo("Loan for ACME");
    assertThat(ended.getValue().getBusinessId()).isEqualTo(businessId);
    assertThat(ended.getValue().getProcessInstanceKey()).isEqualTo(processInstanceKey);
    assertThat(ended.getValue().getBpmnProcessId()).isEqualTo(processId);
    assertThat(ended.getValue().getProcessDefinitionKey())
        .isEqualTo(created.getValue().getProcessDefinitionKey());
    assertThat(ended.getValue().getTenantId()).isEqualTo(created.getValue().getTenantId());
  }

  // ---------------------------------------------------------------------------------------------
  // No case
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldNotWriteCaseEventsForProcessInstanceWithoutCase() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("wait", task -> task.zeebeJobType(processId))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // when
    ENGINE.job().ofInstance(processInstanceKey).withType(processId).complete();
    awaitProcessEnd(processInstanceKey, ProcessInstanceIntent.ELEMENT_COMPLETED);

    // then
    assertNoCaseRecordsBeforeMarker(Set.of(processInstanceKey));
  }

  @Test
  public void shouldNotWriteCaseEventsForCaseProcessCalledByCallActivity() {
    // given
    final var childId = Strings.newRandomValidBpmnId();
    final var parentId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(childId)
                .zeebeCase("=" + TITLE_VARIABLE)
                .startEvent()
                .serviceTask("wait", task -> task.zeebeJobType(childId))
                .endEvent()
                .done())
        .withXmlResource(
            Bpmn.createExecutableProcess(parentId)
                .startEvent()
                .callActivity("call", call -> call.zeebeProcessId(childId))
                .endEvent()
                .done())
        .deploy();
    final long parentKey = ENGINE.processInstance().ofBpmnProcessId(parentId).create();
    final long childKey = awaitProcessInstanceKey(childId);

    // when
    ENGINE.job().ofInstance(childKey).withType(childId).complete();
    awaitProcessEnd(parentKey, ProcessInstanceIntent.ELEMENT_COMPLETED);

    // then
    assertNoCaseRecordsBeforeMarker(Set.of(parentKey, childKey));
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  /**
   * Deploys a case-marked process that waits at the service task {@code wait} (job type = process
   * id) and ends.
   */
  private static String deploy(final UnaryOperator<ProcessBuilder> customizer) {
    final var processId = Strings.newRandomValidBpmnId();
    final ProcessBuilder process =
        customizer.apply(Bpmn.createExecutableProcess(processId).zeebeCase("=" + TITLE_VARIABLE));
    final BpmnModelInstance model =
        process
            .startEvent()
            .serviceTask("wait", task -> task.zeebeJobType(processId))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(model).deploy();
    return processId;
  }

  private static long createInstance(final String processId) {
    return ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable(TITLE_VARIABLE, "my case")
        .create();
  }

  private static long awaitProcessInstanceKey(final String processId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withBpmnProcessId(processId)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst()
        .getValue()
        .getProcessInstanceKey();
  }

  private static Record<CaseRecordValue> awaitCaseCreated(final long processInstanceKey) {
    return awaitCaseEnd(processInstanceKey, CaseIntent.CREATED);
  }

  private static Record<CaseRecordValue> awaitCaseEnd(
      final long processInstanceKey, final CaseIntent intent) {
    return RecordingExporter.caseRecords(intent)
        .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
        .getFirst();
  }

  private static Record<ProcessInstanceRecordValue> awaitProcessEnd(
      final long processInstanceKey, final ProcessInstanceIntent intent) {
    return RecordingExporter.processInstanceRecords(intent)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst();
  }

  /**
   * Asserts that the case end event is the case of the process instance with the end state, and
   * that it is written in the same processing step as the process instance end event, after it.
   */
  private static void assertCaseEnded(
      final Record<CaseRecordValue> created,
      final long processInstanceKey,
      final CaseIntent caseIntent,
      final CaseLifecycleState expectedState,
      final ProcessInstanceIntent processIntent) {
    final var caseEnd = awaitCaseEnd(processInstanceKey, caseIntent);
    final var processEnd = awaitProcessEnd(processInstanceKey, processIntent);

    assertThat(caseEnd.getKey()).isEqualTo(created.getValue().getCaseKey());
    assertThat(caseEnd.getValue().getCaseKey()).isEqualTo(created.getValue().getCaseKey());
    assertThat(caseEnd.getValue().getState()).isEqualTo(expectedState);
    assertThat(caseEnd.getSourceRecordPosition()).isEqualTo(processEnd.getSourceRecordPosition());
    assertThat(caseEnd.getPosition()).isGreaterThan(processEnd.getPosition());
  }

  /**
   * Creates a marker process instance and asserts that no case record of the given process
   * instances exists up to its activation. A case event would be written right after the process
   * event in the same step, so limiting the stream to the process event itself would hide it.
   */
  private static void assertNoCaseRecordsBeforeMarker(final Set<Long> processInstanceKeys) {
    final var markerId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(markerId)
                .startEvent()
                .serviceTask("wait", task -> task.zeebeJobType(markerId))
                .endEvent()
                .done())
        .deploy();
    final long markerKey = ENGINE.processInstance().ofBpmnProcessId(markerId).create();
    final var markerActivated = awaitProcessEnd(markerKey, ProcessInstanceIntent.ELEMENT_ACTIVATED);

    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == markerActivated.getPosition())
                .withValueType(ValueType.CASE)
                .filter(
                    record ->
                        processInstanceKeys.contains(
                            ((CaseRecordValue) record.getValue()).getProcessInstanceKey())))
        .isEmpty();
  }
}
