/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.importing.engine.service.zeebe;

import static io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichment.KIND_AGENT_INCIDENT;
import static io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichment.KIND_LIMIT;
import static io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichment.KIND_TOOL_INCIDENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.persistence.incident.IncidentDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto.FailureReasonDto;
import io.camunda.optimize.dto.optimize.query.process.FlowNodeInstanceDto;
import io.camunda.optimize.service.importing.engine.service.zeebe.AgentRunEnrichment.Result;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentRunEnrichmentTest {

  private static final OffsetDateTime START =
      OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.UTC);
  private static final OffsetDateTime NOW = START.plusDays(1);
  private static final String PROCESS = "orderSupport";
  private static final String AGENT = "supportAgent";
  private static final String TOOL = "searchOrders";
  private static final String MAX_CALLS_MESSAGE =
      "Maximum number of model calls reached | Error variables: {error={type=io.camunda.connector"
          + ".api.error.ConnectorException, message=Maximum number of model calls reached,"
          + " code=MAXIMUM_NUMBER_OF_MODEL_CALLS_REACHED}}";
  private static final String FAILED_CALL_MESSAGE =
      "Model call failed | Error variables: {error={code=FAILED_MODEL_CALL,"
          + " type=io.camunda.connector.api.error.ConnectorException, message=Model call failed}}";

  @Test
  void shouldReportNoIncidentsForARunWithoutIncidents() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance = processInstance(List.of(node("100", AGENT)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.toolIncidentCount()).isZero();
    assertThat(result.failureReasons()).isEmpty();
    assertThat(result.rootProcessDefinitionKey()).isEqualTo(PROCESS);
    assertThat(result.enrichedAt()).isEqualTo(NOW);
  }

  @Test
  void shouldMatchAnAgentIncidentByItsElementInstanceKey() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT)), incident("100", 30, FAILED_CALL_MESSAGE));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isTrue();
    assertThat(result.failureReasons())
        .extracting(
            FailureReasonDto::getKind,
            FailureReasonDto::getFlowNodeId,
            FailureReasonDto::getErrorType,
            FailureReasonDto::getCount)
        .containsExactly(tuple(KIND_AGENT_INCIDENT, AGENT, "FAILED_MODEL_CALL", 1L));
  }

  @Test
  void shouldMatchAnAgentIncidentByItsElementIdAfterTheProcessImportReplacedTheKey() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT)), incident(AGENT, 30, FAILED_CALL_MESSAGE));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isTrue();
  }

  @Test
  void shouldNotCountAnIncidentOnAnElementThatIsNotTheAgentOrOneOfItsTools() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("200", "sendInvoice")),
            incident("200", 30, "boom"),
            incident("sendInvoice", 40, "boom"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.toolIncidentCount()).isZero();
    assertThat(result.failureReasons()).isEmpty();
  }

  @Test
  void shouldCountToolIncidentsByElementInstanceKeyAndByElementId() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("101", TOOL), node("102", TOOL)),
            incident("101", 20, "Tool failed"),
            incident(TOOL, 30, "Tool failed"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.toolIncidentCount()).isEqualTo(2L);
    assertThat(result.failureReasons())
        .extracting(
            FailureReasonDto::getKind, FailureReasonDto::getFlowNodeId, FailureReasonDto::getCount)
        .containsExactly(tuple(KIND_TOOL_INCIDENT, TOOL, 2L));
  }

  @Test
  void shouldGiveEachRunOnlyItsOwnIncidentWhenRunsFollowEachOther() {
    // given
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("110", AGENT)),
            incident(AGENT, 30, "first failed"),
            incident(AGENT, 150, "second failed"));
    final List<AgentRunDto> runs = List.of(first, second);

    // when
    final Result firstResult =
        AgentRunEnrichment.calculate(first, runs, processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, runs, processInstance, null, NOW);

    // then
    assertThat(firstResult.failureReasons())
        .extracting(FailureReasonDto::getMessage)
        .containsExactly("first failed");
    assertThat(secondResult.failureReasons())
        .extracting(FailureReasonDto::getMessage)
        .containsExactly("second failed");
  }

  @Test
  void shouldMatchAnIncidentByElementInstanceKeyToItsRunEvenWhenAnotherRunWasActive() {
    // given
    final AgentRunDto first = run("1", 0, 200, "100");
    final AgentRunDto second = run("2", 0, 200, "110");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT), node("110", AGENT)), incident("110", 30, "x"));
    final List<AgentRunDto> runs = List.of(first, second);

    // when
    final Result firstResult =
        AgentRunEnrichment.calculate(first, runs, processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, runs, processInstance, null, NOW);

    // then
    assertThat(firstResult.hasIncident()).isFalse();
    assertThat(secondResult.hasIncident()).isTrue();
  }

  @Test
  void shouldGiveAnIncidentAfterTheLastUsageToTheLatestRunThatStartedBeforeIt() {
    // given
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("110", AGENT)), incident(AGENT, 90, "failed call"));
    final List<AgentRunDto> runs = List.of(first, second);

    // when
    final Result firstResult =
        AgentRunEnrichment.calculate(first, runs, processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, runs, processInstance, null, NOW);

    // then
    assertThat(firstResult.hasIncident()).isTrue();
    assertThat(secondResult.hasIncident()).isFalse();
  }

  @Test
  void shouldGiveAnIncidentToEveryRunActiveAtThatTime() {
    // given parallel runs of a multi-instance agent, a known limit of matching by element ID
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 0, 60, "110");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT), node("110", AGENT)), incident(AGENT, 30, "x"));
    final List<AgentRunDto> runs = List.of(first, second);

    // when
    final Result firstResult =
        AgentRunEnrichment.calculate(first, runs, processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, runs, processInstance, null, NOW);

    // then
    assertThat(firstResult.hasIncident()).isTrue();
    assertThat(secondResult.hasIncident()).isTrue();
  }

  @Test
  void shouldNotSplitIncidentsBetweenRunsOfDifferentAgents() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final AgentRunDto otherAgentRun = run("2", 0, 60, "300");
    otherAgentRun.setFlowNodeId("billingAgent");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("300", "billingAgent")), incident(AGENT, 30, "x"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run, otherAgentRun), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isTrue();
  }

  @Test
  void shouldGroupIncidentsByElementAndErrorCodeWithTheFirstMessage() {
    // given
    final AgentRunDto run = run("1", 0, 600, "100");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT)),
            incident(AGENT, 300, FAILED_CALL_MESSAGE + " later"),
            incident(AGENT, 100, FAILED_CALL_MESSAGE),
            incident(AGENT, 200, MAX_CALLS_MESSAGE));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.failureReasons())
        .extracting(
            FailureReasonDto::getErrorType,
            FailureReasonDto::getMessage,
            FailureReasonDto::getCount)
        .containsExactly(
            tuple("FAILED_MODEL_CALL", FAILED_CALL_MESSAGE, 2L),
            tuple("MAXIMUM_NUMBER_OF_MODEL_CALLS_REACHED", MAX_CALLS_MESSAGE, 1L));
  }

  @Test
  void shouldAddOneReasonPerLimitTheRunReached() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setLimitHit(List.of("MODEL_CALLS", "TOKENS"));
    final ProcessInstanceDto processInstance = processInstance(List.of(node("100", AGENT)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.failureReasons())
        .extracting(
            FailureReasonDto::getKind, FailureReasonDto::getLimit, FailureReasonDto::getCount)
        .containsExactly(tuple(KIND_LIMIT, "MODEL_CALLS", 1L), tuple(KIND_LIMIT, "TOKENS", 1L));
  }

  @Test
  void shouldCutLongIncidentMessages() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final String longMessage = "x".repeat(AgentRunEnrichment.MAX_MESSAGE_LENGTH + 100);
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT)), incident("100", 30, longMessage));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.failureReasons())
        .singleElement()
        .satisfies(
            reason ->
                assertThat(reason.getMessage()).hasSize(AgentRunEnrichment.MAX_MESSAGE_LENGTH));
  }

  @Test
  void shouldReadTheConnectorErrorCodeFromTheErrorVariables() {
    assertThat(AgentRunEnrichment.errorCode(MAX_CALLS_MESSAGE))
        .isEqualTo("MAXIMUM_NUMBER_OF_MODEL_CALLS_REACHED");
    assertThat(AgentRunEnrichment.errorCode(FAILED_CALL_MESSAGE)).isEqualTo("FAILED_MODEL_CALL");
    assertThat(
            AgentRunEnrichment.errorCode(
                "Tool failed, code=WRONG | Error variables: {error={message=see code=WRONG"
                    + " here, code=TOOL_INPUT_SCHEMA_INVALID}}"))
        .isEqualTo("TOOL_INPUT_SCHEMA_INVALID");
  }

  @Test
  void shouldReadNoErrorCodeWhenTheMessageHasNone() {
    assertThat(AgentRunEnrichment.errorCode(null)).isNull();
    assertThat(AgentRunEnrichment.errorCode("Expected result of the expression to be a list"))
        .isNull();
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={type=java.lang.IllegalStateException,"
                    + " message=Failed}}"))
        .isNull();
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={type=io.camunda.Exception, message=Fai"))
        .isNull();
  }

  @Test
  void shouldTakeTheProcessOfTheRunAsTheRootWhenItIsTheTopLevelProcessInstance() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance = processInstance(List.of(node("100", AGENT)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, "ignored", NOW);

    // then
    assertThat(result.rootProcessDefinitionKey()).isEqualTo(PROCESS);
  }

  @Test
  void shouldTakeTheGivenRootProcessForARunInACalledProcess() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setRootProcessInstanceId("900");
    final ProcessInstanceDto processInstance = processInstance(List.of(node("100", AGENT)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, "orderIntake", NOW);

    // then
    assertThat(result.rootProcessDefinitionKey()).isEqualTo("orderIntake");
  }

  @Test
  void shouldGiveTheSameResultWhenCalculatedTwice() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setToolFlowNodeIds(List.of(TOOL));
    run.setLimitHit(List.of("MODEL_CALLS"));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("101", TOOL)),
            incident("100", 30, MAX_CALLS_MESSAGE),
            incident(TOOL, 20, "Tool failed"));

    // when
    final Result first =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);
    final Result second =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(second).isEqualTo(first);
  }

  @Test
  void shouldNotGiveAnyRunAnIncidentOnAnAgentElementInstanceThatNoRunHolds() {
    // given an agent element instance that failed before it created a run
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT), node("110", AGENT)), incident("110", 30, "x"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.failureReasons()).isEmpty();
  }

  @Test
  void shouldNotGiveARunAnIncidentFromBeforeItsStart() {
    // given
    final AgentRunDto run = run("1", 60, 120, "100");
    run.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("101", TOOL)),
            incident(AGENT, 30, "before the run"),
            incident(TOOL, 30, "before the run"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.toolIncidentCount()).isZero();
  }

  @Test
  void shouldNotGiveAnyOfSeveralRunsAnIncidentFromBeforeAllOfThem() {
    // given
    final AgentRunDto first = run("1", 60, 120, "100");
    final AgentRunDto second = run("2", 180, 240, "110");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT), node("110", AGENT)), incident(AGENT, 30, "x"));
    final List<AgentRunDto> runs = List.of(first, second);

    // when
    final Result firstResult =
        AgentRunEnrichment.calculate(first, runs, processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, runs, processInstance, null, NOW);

    // then
    assertThat(firstResult.hasIncident()).isFalse();
    assertThat(secondResult.hasIncident()).isFalse();
  }

  @Test
  void shouldReadOnlyTheCodeOfTheErrorObjectNotOfItsVariables() {
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={code=FAILED_MODEL_CALL,"
                    + " variables={response={code=REMOTE}}}}"))
        .isEqualTo("FAILED_MODEL_CALL");
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={variables={response={code=REMOTE},"
                    + " status=500}, message=Failed, code=FAILED_MODEL_CALL}}"))
        .isEqualTo("FAILED_MODEL_CALL");
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={type=io.camunda.Exception,"
                    + " variables={code=REMOTE}, message=Failed}}"))
        .isNull();
  }

  @Test
  void shouldReadNoErrorCodeWhenTheMessageEndsInTheCode() {
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={message=Failed, code=FAILED_MO"))
        .isNull();
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={message=Failed, code=FAILED_MODEL_CALL"))
        .isNull();
  }

  @Test
  void shouldGiveAnIncidentAfterTheLastUsageToEveryParallelRunThatStartedLatest() {
    // given parallel runs that start together, and a failed model call after their last usage
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 0, 60, "110");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT), node("110", AGENT)), incident(AGENT, 90, "x"));

    // when the order of the runs changes
    final Result firstResult =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, List.of(second, first), processInstance, null, NOW);
    final Result firstReversedResult =
        AgentRunEnrichment.calculate(first, List.of(second, first), processInstance, null, NOW);

    // then
    assertThat(firstResult.hasIncident()).isTrue();
    assertThat(secondResult.hasIncident()).isTrue();
    assertThat(firstReversedResult.hasIncident()).isTrue();
  }

  @Test
  void shouldReadAnErrorCodeThatContainsSpaces() {
    assertThat(
            AgentRunEnrichment.errorCode(
                "Upload failed | Error variables: {error={message=Upload failed,"
                    + " code=Failed to upload file}}"))
        .isEqualTo("Failed to upload file");
    assertThat(
            AgentRunEnrichment.errorCode(
                "Upload failed | Error variables: {error={code=Failed to upload file,"
                    + " message=Upload failed}}"))
        .isEqualTo("Failed to upload file");
  }

  @Test
  void shouldSumTheDurationsOfTheRunsElementInstances() {
    // given -- the run went through the agent element twice, with a user task in between
    final AgentRunDto run = run("1", 0, 600, "100", "102");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(
                node("100", AGENT, 60_000L),
                node("101", "askCustomer", 300_000L),
                node("102", AGENT, 45_000L)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.durationMs()).isEqualTo(105_000L);
  }

  @Test
  void shouldGiveEachRunOfAMultiInstanceAgentOnlyItsOwnDuration() {
    // given -- a parallel multi-instance agent: one run for each child element instance
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 0, 90, "101");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT, 60_000L), node("101", AGENT, 90_000L)));

    // when
    final Result firstResult =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, List.of(first, second), processInstance, null, NOW);

    // then
    assertThat(firstResult.durationMs()).isEqualTo(60_000L);
    assertThat(secondResult.durationMs()).isEqualTo(90_000L);
  }

  @Test
  void shouldGiveNoDurationWhenNoElementInstanceOfTheRunHasOne() {
    // given -- the element instance is not stored, or has not ended
    final AgentRunDto run = run("1", 0, 60, "100", "101");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("101", AGENT), node("102", AGENT, 30_000L)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.durationMs()).isNull();
  }

  @Test
  void shouldCountAnElementInstanceThatIsStoredTwiceOnlyOnce() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT, 60_000L), node("100", AGENT, 60_000L)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.durationMs()).isEqualTo(60_000L);
  }

  private static AgentRunDto run(
      final String id,
      final long startSeconds,
      final long lastActivitySeconds,
      final String... elementInstanceKeys) {
    final AgentRunDto run = new AgentRunDto();
    run.setAgentInstanceId(id);
    run.setFlowNodeId(AGENT);
    run.setFlowNodeInstanceIds(List.of(elementInstanceKeys));
    run.setProcessDefinitionKey(PROCESS);
    run.setProcessInstanceId("500");
    run.setRootProcessInstanceId("500");
    run.setStartDate(START.plusSeconds(startSeconds));
    run.setLastActivityDate(START.plusSeconds(lastActivitySeconds));
    return run;
  }

  private static ProcessInstanceDto processInstance(
      final List<FlowNodeInstanceDto> nodes, final IncidentDto... incidents) {
    final ProcessInstanceDto processInstance = new ProcessInstanceDto();
    processInstance.setProcessInstanceId("500");
    processInstance.setProcessDefinitionKey(PROCESS);
    processInstance.setFlowNodeInstances(new ArrayList<>(nodes));
    processInstance.setIncidents(new ArrayList<>(List.of(incidents)));
    return processInstance;
  }

  private static FlowNodeInstanceDto node(final String instanceKey, final String elementId) {
    final FlowNodeInstanceDto node = new FlowNodeInstanceDto();
    node.setFlowNodeInstanceId(instanceKey);
    node.setFlowNodeId(elementId);
    return node;
  }

  private static FlowNodeInstanceDto node(
      final String instanceKey, final String elementId, final long durationMs) {
    final FlowNodeInstanceDto node = node(instanceKey, elementId);
    node.setTotalDurationInMs(durationMs);
    return node;
  }

  private static IncidentDto incident(
      final String activityId, final long secondsAfterStart, final String message) {
    final IncidentDto incident = new IncidentDto();
    incident.setId(activityId + "-" + secondsAfterStart);
    incident.setActivityId(activityId);
    incident.setCreateTime(START.plusSeconds(secondsAfterStart));
    incident.setIncidentMessage(message);
    return incident;
  }
}
