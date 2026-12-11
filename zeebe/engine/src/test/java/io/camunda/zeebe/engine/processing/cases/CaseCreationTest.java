/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

public final class CaseCreationTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String TITLE_VARIABLE = "loanTitle";
  private static final String PROCESS_NAME = "Loan application";

  /**
   * The stages of the process that is built by {@link #caseProcess}, with their graph: stage-a
   * starts the case and has no next stage, stage-b is an event sub-process stage.
   */
  private static final Tuple[] STAGES = {
    tuple("stage-a", "Stage A", CaseStageState.NOT_STARTED, true, Collections.emptyList(), false),
    tuple("stage-b", "Stage B", CaseStageState.NOT_STARTED, false, Collections.emptyList(), true)
  };

  private static final Tuple[] NO_STAGES = {};

  @Rule public final RecordingExporterTestWatcher watcher = new RecordingExporterTestWatcher();

  // ---------------------------------------------------------------------------------------------
  // Creation paths
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldCreateCaseWithTitleFromCreationVariable() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "my case")
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, "my case");
  }

  @Test
  public void shouldCreateCaseWithAllStagesNotStarted() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final var created = awaitCaseCreated(processInstanceKey);
    assertThat(awaitCaseStagesCreated(processInstanceKey))
        .extracting(
            record -> record.getValue().getElementId(),
            record -> record.getValue().getName(),
            record -> record.getValue().getState())
        .containsExactly(
            tuple("stage-a", "Stage A", CaseStageState.NOT_STARTED),
            tuple("stage-b", "Stage B", CaseStageState.NOT_STARTED));
    assertThat(awaitCaseStagesCreated(processInstanceKey))
        .allSatisfy(
            record -> {
              assertThat(record.getKey()).isEqualTo(created.getValue().getCaseKey());
              assertThat(record.getPosition()).isGreaterThan(created.getPosition());
            });
  }

  @Test
  public void shouldCreateStageMarkedAsAlternative() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final ProcessBuilder process =
        Bpmn.createExecutableProcess(processId).zeebeCase("=" + TITLE_VARIABLE);
    final var flow =
        process
            .startEvent()
            .serviceTask("wait", task -> task.zeebeJobType(processId))
            .subProcess(
                "stage-a",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    process.eventSubProcess(
        "stage-b",
        stage ->
            stage.zeebeStage(true).startEvent().signal(Strings.newRandomValidBpmnId()).endEvent());
    deploy(flow.endEvent().done());

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertThat(awaitCaseStagesCreated(processInstanceKey))
        .extracting(
            record -> record.getValue().getElementId(), record -> record.getValue().isAlternative())
        .containsExactly(tuple("stage-a", false), tuple("stage-b", true));
  }

  @Test
  public void shouldCreateStagesWithGraphOfLoanCase() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(loanCaseProcess(processId));

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("outcome", "underwriter")
            .create();

    // then
    assertThat(awaitCaseStagesCreated(processInstanceKey))
        .extracting(
            record -> record.getValue().getElementId(),
            record -> record.getValue().isAlternative(),
            record -> record.getValue().isStart(),
            record -> record.getValue().getNextStageIds())
        .containsExactly(
            tuple("application-received", false, true, List.of("documents-checked")),
            tuple("documents-checked", false, false, List.of("credit-assessment")),
            tuple(
                "credit-assessment",
                false,
                false,
                List.of("underwriter-review", "manual-verification", "documents-checked")),
            tuple("underwriter-review", false, false, List.of("decision")),
            tuple("manual-verification", true, false, List.of("decision")),
            tuple("decision", false, false, List.of()),
            tuple("application-withdrawn", true, false, List.of()));
  }

  @Test
  public void shouldDeployCaseWithNonLinearStageGraph() {
    // given
    final var processId = Strings.newRandomValidBpmnId();

    // when
    final var deployment =
        ENGINE.deployment().withXmlResource(nonLinearCaseProcess(processId)).deploy();

    // then
    Assertions.assertThat(deployment)
        .hasRecordType(RecordType.EVENT)
        .hasIntent(DeploymentIntent.CREATED);

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertThat(awaitCaseStagesCreated(processInstanceKey))
        .extracting(
            record -> record.getValue().getElementId(),
            record -> record.getValue().isStart(),
            record -> record.getValue().getNextStageIds())
        .containsExactlyInAnyOrder(
            tuple("x", true, List.of("p", "q")),
            tuple("p", false, List.of("z")),
            tuple("q", false, List.of("z")),
            tuple("y", true, List.of("z")),
            tuple("z", false, List.of()));
  }

  @Test
  public void shouldCreateCaseWhenCreatingWithAwaitingResult() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "awaited case")
            .withResult()
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, "awaited case");
  }

  @Test
  public void shouldCreateCaseWhenCreatingWithStartInstructions() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "instructed case")
            .withStartInstruction("wait")
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, "instructed case");
  }

  @Test
  public void shouldCreateCaseWhenMessageStartEventTriggers() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var messageName = Strings.newRandomValidBpmnId();
    deploy(caseProcess(processId, start -> start.message(messageName)));

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("key-" + processId)
        .withVariables(Map.of(TITLE_VARIABLE, "message case"))
        .publish();

    // then
    assertCaseCreated(awaitProcessInstanceKey(processId), processId, "message case");
  }

  @Test
  public void shouldCreateCaseWhenBufferedMessageStartsNewInstance() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var messageName = Strings.newRandomValidBpmnId();
    final var correlationKey = "key-" + processId;
    deploy(caseProcess(processId, start -> start.message(messageName)));

    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey(correlationKey)
        .withVariables(Map.of(TITLE_VARIABLE, "first case"))
        .publish();
    final var firstProcessInstanceKey = awaitProcessInstanceKey(processId);

    // the instance holds the correlation key, so the message is buffered
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey(correlationKey)
        .withVariables(Map.of(TITLE_VARIABLE, "buffered case"))
        .publish();

    // when
    ENGINE.job().ofInstance(firstProcessInstanceKey).withType(processId).complete();

    // then
    final var secondProcessInstanceKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withBpmnProcessId(processId)
            .withElementType(BpmnElementType.PROCESS)
            .skip(1)
            .getFirst()
            .getValue()
            .getProcessInstanceKey();
    assertCaseCreated(firstProcessInstanceKey, processId, "first case");
    assertCaseCreated(secondProcessInstanceKey, processId, "buffered case");
  }

  @Test
  public void shouldCreateCaseWhenTimerStartEventTriggers() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var processDefinitionKey =
        ENGINE
            .deployment()
            .withXmlResource(caseProcess(processId, start -> start.timerWithCycle("R1/PT1S")))
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();
    RecordingExporter.timerRecords(TimerIntent.CREATED)
        .withProcessDefinitionKey(processDefinitionKey)
        .await();

    // when
    ENGINE.increaseTime(Duration.ofMinutes(1));

    // then
    assertCaseCreated(awaitProcessInstanceKey(processId), processId, processId);
  }

  @Test
  public void shouldCreateCaseWhenSignalStartEventTriggers() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var signalName = Strings.newRandomValidBpmnId();
    deploy(caseProcess(processId, start -> start.signal(signalName)));

    // when
    ENGINE
        .signal()
        .withSignalName(signalName)
        .withVariables(Map.of(TITLE_VARIABLE, "signal case"))
        .broadcast();

    // then
    assertCaseCreated(awaitProcessInstanceKey(processId), processId, "signal case");
  }

  @Test
  public void shouldCreateCaseWhenConditionalStartEventTriggers() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(
        caseProcess(
            processId,
            start -> start.condition(c -> c.condition("=caseCondition = \"" + processId + "\""))));

    // when
    ENGINE
        .conditionalEvaluation()
        .withVariables(Map.of("caseCondition", processId, TITLE_VARIABLE, "conditional case"))
        .evaluate();

    // then
    assertCaseCreated(awaitProcessInstanceKey(processId), processId, "conditional case");
  }

  @Test
  public void shouldCreateCaseForProcessThatCompletesStraightAway() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .endEvent()
            .done());

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "short-lived case")
            .create();

    // then
    assertCaseCreated(
        processInstanceKey,
        processId,
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        "short-lived case",
        "",
        NO_STAGES);
  }

  // ---------------------------------------------------------------------------------------------
  // Ordering: same step, before activation
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldCreateCaseInTheStepThatCreatesTheProcessInstance() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    final var created = awaitCaseCreated(processInstanceKey);
    final var instanceCreated =
        RecordingExporter.processInstanceCreationRecords()
            .withIntent(ProcessInstanceCreationIntent.CREATED)
            .withInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(created.getSourceRecordPosition())
        .isEqualTo(instanceCreated.getSourceRecordPosition());
  }

  @Test
  public void shouldCreateCaseBeforeProcessInstanceIsActivated() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertCaseCreatedBeforeProcessInstanceIsActivated(processInstanceKey);
  }

  @Test
  public void shouldCreateCaseBeforeStartInstructionsAreActivated() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .subProcess(
                "stage",
                stage ->
                    stage
                        .name("Stage")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .userTask("task")
                        .endEvent())
            .endEvent()
            .done());

    // when
    final var processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withStartInstruction("task").create();

    // then
    final var created = awaitCaseCreated(processInstanceKey);
    final var processActivating = awaitProcessActivating(processInstanceKey);
    final var targetFlowScopeActivating =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId("stage")
            .getFirst();
    assertThat(created.getPosition())
        .isLessThan(processActivating.getPosition())
        .isLessThan(targetFlowScopeActivating.getPosition());
  }

  @Test
  public void shouldCreateCaseBeforeProcessInstanceIsActivatedByMessageStartEvent() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var messageName = Strings.newRandomValidBpmnId();
    deploy(caseProcess(processId, start -> start.message(messageName)));

    // when
    ENGINE.message().withName(messageName).withCorrelationKey("key-" + processId).publish();

    // then
    assertCaseCreatedBeforeProcessInstanceIsActivated(awaitProcessInstanceKey(processId));
  }

  // ---------------------------------------------------------------------------------------------
  // Title
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldUseProcessNameAsTitleWhenTitleVariableIsMissing() {
    // given
    final var processId = deployNamedCaseProcess();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("unrelated", "value")
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, PROCESS_NAME);
  }

  @Test
  public void shouldUseStaticTitleAsIs() {
    // given
    final var processId = deployCaseProcessWithTitle("Loan application");

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertTitle(processInstanceKey, processId, "Loan application");
  }

  @Test
  public void shouldNotTypeStaticTitle() {
    // given
    final var numberLike = deployCaseProcessWithTitle("007");
    final var nullLike = deployCaseProcessWithTitle("null");

    // when
    final var numberLikeKey = ENGINE.processInstance().ofBpmnProcessId(numberLike).create();
    final var nullLikeKey = ENGINE.processInstance().ofBpmnProcessId(nullLike).create();

    // then
    assertTitle(numberLikeKey, numberLike, "007");
    assertTitle(nullLikeKey, nullLike, "null");
  }

  @Test
  public void shouldEvaluateFeelExpressionOverVariables() {
    // given
    final var processId = deployCaseProcessWithTitle("=\"Loan for \" + customer");

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("customer", "ACME")
            .create();

    // then
    assertTitle(processInstanceKey, processId, "Loan for ACME");
  }

  @Test
  public void shouldUseNumberResultAsTitle() {
    // given
    final var processId = deployCaseProcessWithTitle("=orderId");

    // when
    final var processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("orderId", 42).create();

    // then
    assertTitle(processInstanceKey, processId, "42");
  }

  @Test
  public void shouldUseBooleanResultAsTitle() {
    // given
    final var processId = deployCaseProcessWithTitle("=approved");

    // when
    final var processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("approved", true).create();

    // then
    assertTitle(processInstanceKey, processId, "true");
  }

  @Test
  public void shouldUseProcessNameWhenStringConcatenationYieldsNull() {
    // given
    final var processId = deployCaseProcessWithTitle("=\"Order \" + orderId", PROCESS_NAME);

    // when
    final var processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(processId).withVariable("orderId", 42).create();

    // then
    assertTitle(processInstanceKey, processId, PROCESS_NAME);
  }

  @Test
  public void shouldUseProcessNameWhenExpressionFails() {
    // given
    final var processId = deployCaseProcessWithTitle("=customer.name", PROCESS_NAME);

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("customer", "not an object")
            .create();

    // then
    assertTitle(processInstanceKey, processId, PROCESS_NAME);
  }

  @Test
  public void shouldUseProcessNameWhenExpressionYieldsBlankText() {
    // given
    final var processId = deployCaseProcessWithTitle("=\"  \"", PROCESS_NAME);

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertTitle(processInstanceKey, processId, PROCESS_NAME);
  }

  @Test
  public void shouldUseProcessNameWhenExpressionYieldsList() {
    // given
    final var processId = deployCaseProcessWithTitle("=[1, 2]", PROCESS_NAME);

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertTitle(processInstanceKey, processId, PROCESS_NAME);
  }

  @Test
  public void shouldUseProcessIdAsTitleWhenProcessHasNoName() {
    // given
    final var processId = deployCaseProcess();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("unrelated", "value")
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, processId);
  }

  @Test
  public void shouldNotUseStartEventOutputMappingAsTitle() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(
        Bpmn.createExecutableProcess(processId)
            .name(PROCESS_NAME)
            .zeebeCase("=" + TITLE_VARIABLE)
            .startEvent()
            .zeebeOutputExpression("\"mapped title\"", TITLE_VARIABLE)
            .userTask()
            .endEvent()
            .done());

    // when
    final var processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();

    // then
    assertCaseCreated(
        processInstanceKey,
        processId,
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        PROCESS_NAME,
        "",
        NO_STAGES);
  }

  // ---------------------------------------------------------------------------------------------
  // Scope
  // ---------------------------------------------------------------------------------------------

  @Test
  public void shouldNotCreateCaseForProcessWithoutCaseMarker() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(Bpmn.createExecutableProcess(processId).startEvent().endEvent().done());

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable(TITLE_VARIABLE, "not a case")
            .create();

    // then
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(processInstanceKey)
                .withValueTypes(ValueType.CASE, ValueType.CASE_STAGE)
                .asList())
        .isEmpty();
  }

  @Test
  public void shouldNotCreateCaseForChildOfCallActivity() {
    // given
    final var childId = Strings.newRandomValidBpmnId();
    final var parentId = Strings.newRandomValidBpmnId();
    ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(childId)
                .zeebeCase("=" + TITLE_VARIABLE)
                .startEvent()
                .endEvent()
                .done())
        .withXmlResource(
            Bpmn.createExecutableProcess(parentId)
                .zeebeCase("=" + TITLE_VARIABLE)
                .startEvent()
                .callActivity("call", c -> c.zeebeProcessId(childId))
                .endEvent()
                .done())
        .deploy();

    // when
    final var parentKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(parentId)
            .withVariable(TITLE_VARIABLE, "parent case")
            .create();

    // then
    assertThat(
            RecordingExporter.records()
                .limitToProcessInstance(parentKey)
                .withValueType(ValueType.CASE)
                .asList())
        .extracting(
            Record::getIntent,
            record -> ((CaseRecordValue) record.getValue()).getProcessInstanceKey())
        .containsExactly(tuple(CaseIntent.CREATED, parentKey));
  }

  @Test
  public void shouldNotCreateCaseWhenCreationIsRejected() {
    // given
    final var processId = deployCaseProcess();

    // when
    ENGINE
        .processInstance()
        .ofBpmnProcessId(processId)
        .withVariable(TITLE_VARIABLE, "rejected case")
        .withStartInstruction("unknown-element")
        .expectRejection()
        .create();
    final var rejection =
        RecordingExporter.processInstanceCreationRecords()
            .onlyCommandRejections()
            .withIntent(ProcessInstanceCreationIntent.CREATE)
            .getFirst();

    // then
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == rejection.getPosition())
                .withValueType(ValueType.CASE)
                .asList())
        .isEmpty();
  }

  @Test
  public void shouldCreateCaseWithBusinessIdOfCreateCommand() {
    // given
    final var processId = deployCaseProcess();
    final var businessId = Strings.newRandomValidBpmnId();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withBusinessId(businessId)
            .withVariable(TITLE_VARIABLE, "business case")
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, "business case", businessId);
  }

  @Test
  public void shouldCreateCaseWithBusinessIdOfMessageStartEvent() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var messageName = Strings.newRandomValidBpmnId();
    final var businessId = Strings.newRandomValidBpmnId();
    deploy(caseProcess(processId, start -> start.message(messageName)));

    // when
    ENGINE
        .message()
        .withName(messageName)
        .withCorrelationKey("key-" + processId)
        .withBusinessId(businessId)
        .withVariables(Map.of(TITLE_VARIABLE, "message business case"))
        .publish();

    // then
    assertCaseCreated(
        awaitProcessInstanceKey(processId), processId, "message business case", businessId);
  }

  @Test
  public void shouldCreateCaseInTheTenantOfTheProcess() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var tenantId = Strings.newRandomValidBpmnId();
    ENGINE.deployment().withXmlResource(caseProcess(processId)).withTenantId(tenantId).deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withTenantId(tenantId)
            .withVariable(TITLE_VARIABLE, "tenant case")
            .create();

    // then
    assertCaseCreated(processInstanceKey, processId, tenantId, "tenant case", "", STAGES);
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------

  private static String deployCaseProcess() {
    final var processId = Strings.newRandomValidBpmnId();
    deploy(caseProcess(processId));
    return processId;
  }

  private static String deployNamedCaseProcess() {
    final var processId = Strings.newRandomValidBpmnId();
    deploy(caseProcess(processId, process -> process.name(PROCESS_NAME), start -> start));
    return processId;
  }

  private static void assertTitle(
      final long processInstanceKey, final String processId, final String title) {
    assertCaseCreated(
        processInstanceKey, processId, TenantOwned.DEFAULT_TENANT_IDENTIFIER, title, "", NO_STAGES);
  }

  private static String deployCaseProcessWithTitle(final String title) {
    return deployCaseProcessWithTitle(title, null);
  }

  private static String deployCaseProcessWithTitle(final String title, final String name) {
    final var processId = Strings.newRandomValidBpmnId();
    final var process = Bpmn.createExecutableProcess(processId);
    if (name != null) {
      process.name(name);
    }
    deploy(process.zeebeCase(title).startEvent().userTask().endEvent().done());
    return processId;
  }

  private static void deploy(final BpmnModelInstance process) {
    ENGINE.deployment().withXmlResource(process).deploy();
  }

  private static BpmnModelInstance caseProcess(final String processId) {
    return caseProcess(processId, start -> start);
  }

  private static BpmnModelInstance caseProcess(
      final String processId, final UnaryOperator<StartEventBuilder> startEvent) {
    return caseProcess(processId, process -> process, startEvent);
  }

  /**
   * Builds a case-marked process that waits at the service task {@code wait} (job type = process
   * id), then runs through the embedded sub-process stage {@code stage-a} and ends. The event
   * sub-process {@code stage-b} is the second stage.
   */
  private static BpmnModelInstance caseProcess(
      final String processId,
      final UnaryOperator<ProcessBuilder> processCustomizer,
      final UnaryOperator<StartEventBuilder> startEvent) {
    final ProcessBuilder process =
        processCustomizer.apply(
            Bpmn.createExecutableProcess(processId).zeebeCase("=" + TITLE_VARIABLE));
    final var flow =
        startEvent
            .apply(process.startEvent())
            .serviceTask("wait", task -> task.zeebeJobType(processId))
            .subProcess(
                "stage-a",
                stage ->
                    stage
                        .name("Stage A")
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .endEvent());
    process.eventSubProcess(
        "stage-b",
        stage ->
            stage
                .name("Stage B")
                .zeebeStage(true)
                .startEvent()
                .signal(Strings.newRandomValidBpmnId())
                .endEvent());
    return flow.endEvent().done();
  }

  /**
   * The loan example of the case design. A credit assessment that finds missing documents loops
   * back to the documents check. The alternative stage manual verification rejoins the main flow
   * before the decision, and the application can be withdrawn at any time. Underwriter review is
   * the non-alternative path from the start to the end.
   */
  private static BpmnModelInstance loanCaseProcess(final String processId) {
    final ProcessBuilder process =
        Bpmn.createExecutableProcess(processId).zeebeCase(TITLE_VARIABLE);
    final var underwriter =
        process
            .startEvent()
            .subProcess(
                "application-received",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "documents-checked",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .subProcess(
                "credit-assessment",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .exclusiveGateway("assessment-outcome")
            .condition("=outcome = \"underwriter\"")
            .subProcess(
                "underwriter-review",
                stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var manual =
        underwriter
            .moveToNode("assessment-outcome")
            .condition("=outcome = \"manual\"")
            .subProcess(
                "manual-verification",
                stage -> stage.zeebeStage(true).embeddedSubProcess().startEvent().endEvent());
    final var join = manual.exclusiveGateway("join");
    underwriter.connectTo("join");
    final var decision =
        join.subProcess(
            "decision", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    underwriter
        .moveToNode("assessment-outcome")
        .condition("=outcome = \"missing\"")
        .connectTo("documents-checked");
    final var end = decision.endEvent();
    process.eventSubProcess(
        "application-withdrawn",
        stage ->
            stage.zeebeStage(true).startEvent().signal(Strings.newRandomValidBpmnId()).endEvent());
    return end.done();
  }

  /**
   * A process with two start events. Each starts its own stage, the first one forks into two stages
   * that merge into a third stage, and the second one leads into that third stage.
   */
  private static BpmnModelInstance nonLinearCaseProcess(final String processId) {
    final ProcessBuilder process =
        Bpmn.createExecutableProcess(processId).zeebeCase(TITLE_VARIABLE);
    final var fork =
        process
            .startEvent()
            .subProcess(
                "x", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent())
            .parallelGateway("fork");
    final var p =
        fork.subProcess(
            "p", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var q =
        fork.subProcess(
            "q", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var merge = p.parallelGateway("merge");
    q.connectTo("merge");
    merge.subProcess("z", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    final var y =
        process
            .startEvent("message-start")
            .message(Strings.newRandomValidBpmnId())
            .subProcess(
                "y", stage -> stage.zeebeStage().embeddedSubProcess().startEvent().endEvent());
    y.connectTo("z");
    return y.done();
  }

  private static long awaitProcessInstanceKey(final String processId) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withBpmnProcessId(processId)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst()
        .getValue()
        .getProcessInstanceKey();
  }

  /**
   * Returns the CASE.CREATED record of the process instance and asserts that it is the only one:
   * the case is created before the process instance is activated, so a duplicate would be written
   * before the process is activated.
   */
  private static Record<CaseRecordValue> awaitCaseCreated(final long processInstanceKey) {
    final var processActivated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() == processActivated.getPosition())
                .withValueType(ValueType.CASE)
                .withIntent(CaseIntent.CREATED)
                .filter(
                    record ->
                        ((CaseRecordValue) record.getValue()).getProcessInstanceKey()
                            == processInstanceKey))
        .describedAs("CASE.CREATED records of process instance %d", processInstanceKey)
        .hasSize(1);

    return RecordingExporter.caseRecords(CaseIntent.CREATED)
        .valueFilter(value -> value.getProcessInstanceKey() == processInstanceKey)
        .getFirst();
  }

  private static void assertCaseCreated(
      final long processInstanceKey, final String processId, final String title) {
    assertCaseCreated(processInstanceKey, processId, title, "");
  }

  private static void assertCaseCreated(
      final long processInstanceKey,
      final String processId,
      final String title,
      final String businessId) {
    assertCaseCreated(
        processInstanceKey,
        processId,
        TenantOwned.DEFAULT_TENANT_IDENTIFIER,
        title,
        businessId,
        STAGES);
  }

  private static void assertCaseCreated(
      final long processInstanceKey,
      final String processId,
      final String tenantId,
      final String title,
      final String businessId,
      final Tuple... stages) {
    final Record<CaseRecordValue> created = awaitCaseCreated(processInstanceKey);
    final ProcessInstanceRecordValue processInstance =
        awaitProcessActivating(processInstanceKey).getValue();

    final long caseKey = created.getValue().getCaseKey();
    assertThat(caseKey).isNotEqualTo(processInstanceKey);
    assertThat(created.getKey()).isEqualTo(caseKey);
    assertThat(created.getValue())
        .extracting(
            CaseRecordValue::getCaseKey,
            CaseRecordValue::getState,
            CaseRecordValue::getProcessInstanceKey,
            CaseRecordValue::getProcessDefinitionKey,
            CaseRecordValue::getBpmnProcessId,
            CaseRecordValue::getTenantId,
            CaseRecordValue::getBusinessId,
            CaseRecordValue::getTitle,
            CaseRecordValue::getStorageOrdinal)
        .containsExactly(
            caseKey,
            CaseLifecycleState.ACTIVE,
            processInstanceKey,
            processInstance.getProcessDefinitionKey(),
            processId,
            tenantId,
            businessId,
            title,
            processInstance.getStorageOrdinal());

    final var stageRecords = awaitCaseStagesCreated(processInstanceKey);
    assertThat(stageRecords)
        .extracting(
            record -> record.getValue().getElementId(),
            record -> record.getValue().getName(),
            record -> record.getValue().getState(),
            record -> record.getValue().isStart(),
            record -> record.getValue().getNextStageIds(),
            record -> record.getValue().isAlternative())
        .containsExactly(stages);
    assertThat(stageRecords)
        .allSatisfy(
            record -> {
              assertThat(record.getKey()).isEqualTo(caseKey);
              assertThat(record.getValue())
                  .extracting(
                      CaseStageRecordValue::getCaseKey,
                      CaseStageRecordValue::getProcessInstanceKey,
                      CaseStageRecordValue::getProcessDefinitionKey,
                      CaseStageRecordValue::getBpmnProcessId,
                      CaseStageRecordValue::getTenantId,
                      CaseStageRecordValue::getStorageOrdinal,
                      CaseStageRecordValue::isAlternative)
                  .containsExactly(
                      caseKey,
                      processInstanceKey,
                      processInstance.getProcessDefinitionKey(),
                      processId,
                      tenantId,
                      processInstance.getStorageOrdinal(),
                      // stage-b is the event sub-process stage, which must be alternative
                      "stage-b".equals(record.getValue().getElementId()));
            });
  }

  /**
   * Returns the CASE_STAGE.CREATED records of the case of the process instance, in the order they
   * were written. The stages are created before the process instance is activated, so only the
   * records up to the activation of the process are considered.
   */
  @SuppressWarnings("unchecked")
  private static List<Record<CaseStageRecordValue>> awaitCaseStagesCreated(
      final long processInstanceKey) {
    final var caseKey = awaitCaseCreated(processInstanceKey).getValue().getCaseKey();
    final var processActivated =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.PROCESS)
            .getFirst();

    return RecordingExporter.records()
        .limit(record -> record.getPosition() == processActivated.getPosition())
        .withValueType(ValueType.CASE_STAGE)
        .withIntent(CaseStageIntent.CREATED)
        .map(record -> (Record<CaseStageRecordValue>) (Record<?>) record)
        .filter(record -> record.getValue().getCaseKey() == caseKey)
        .toList();
  }

  private static void assertCaseCreatedBeforeProcessInstanceIsActivated(
      final long processInstanceKey) {
    final var created = awaitCaseCreated(processInstanceKey);
    final var firstActivating =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(created.getPosition()).isLessThan(firstActivating.getPosition());
  }

  private static Record<ProcessInstanceRecordValue> awaitProcessActivating(
      final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst();
  }
}
