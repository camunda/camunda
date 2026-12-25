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
  private static final String FAILED_CALL_MESSAGE = failedCallMessage("Model call failed");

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
  void shouldCountNoToolIncidentForARunWhoseToolsAreNotImportedYet() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setToolFlowNodeIds(null);
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT), node("101", TOOL)), incident(TOOL, 30, "Tool failed"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.toolIncidentCount()).isZero();
    assertThat(result.failureReasons()).isEmpty();
  }

  @Test
  void shouldGiveEachRunOnlyItsOwnIncidentWhenRunsFollowEachOther() {
    // given
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 60L), node("110", AGENT, 120, 180L)),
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
  void shouldGiveAFailedModelCallAfterTheLastUsageToTheRunWhoseElementInstanceWasOpen() {
    // given a failed model call, which reports no usage
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 100L), node("110", AGENT, 120, 180L)),
            incident(AGENT, 90, "failed call"));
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
  void shouldGiveAnAgentIncidentToEveryRunWithAnElementInstanceOpenAtItsTime() {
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
            incident(AGENT, 300, failedCallMessage("Model call failed again")),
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
            tuple("FAILED_MODEL_CALL", "Model call failed", 2L),
            tuple(
                "MAXIMUM_NUMBER_OF_MODEL_CALLS_REACHED",
                "Maximum number of model calls reached",
                1L));
  }

  @Test
  void shouldTakeTheFirstMessageByResolveTimeForAnIncidentWithoutCreateTime() {
    // given an earlier incident whose CREATED record Optimize does not have
    final AgentRunDto run = run("1", 0, 600, "100");
    final IncidentDto resolvedOnly = incident(AGENT, 0, FAILED_CALL_MESSAGE);
    resolvedOnly.setCreateTime(null);
    resolvedOnly.setEndTime(START.plusSeconds(100));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT)),
            incident(AGENT, 200, failedCallMessage("Model call failed again")),
            resolvedOnly);

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.failureReasons())
        .extracting(FailureReasonDto::getMessage, FailureReasonDto::getCount)
        .containsExactly(tuple("Model call failed", 2L));
  }

  @Test
  void shouldTakeTheSameMessageForIncidentsAtTheSameTimeWhateverTheirOrder() {
    // given two incidents of one reason at the same time
    final AgentRunDto run = run("1", 0, 600, "100");
    final IncidentDto first = incident(AGENT, 100, FAILED_CALL_MESSAGE);
    first.setId("a");
    final IncidentDto second = incident(AGENT, 100, failedCallMessage("Model call failed again"));
    second.setId("b");

    // when
    final Result inOrder =
        AgentRunEnrichment.calculate(
            run,
            List.of(run),
            processInstance(List.of(node("100", AGENT)), first, second),
            null,
            NOW);
    final Result reversed =
        AgentRunEnrichment.calculate(
            run,
            List.of(run),
            processInstance(List.of(node("100", AGENT)), second, first),
            null,
            NOW);

    // then
    assertThat(inOrder.failureReasons())
        .extracting(FailureReasonDto::getMessage)
        .containsExactly("Model call failed");
    assertThat(reversed.failureReasons()).isEqualTo(inOrder.failureReasons());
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
    // when / then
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
    // when / then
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
            List.of(node("100", AGENT, 60, 120L), node("101", TOOL, 60, 120L)),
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
        processInstance(
            List.of(node("100", AGENT, 60, 120L), node("110", AGENT, 180, 240L)),
            incident(AGENT, 30, "x"));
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
    // when / then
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
    // when / then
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
  void shouldGiveAToolIncidentAfterTheLastUsageToEveryParallelRunWhateverTheOrderOfTheRuns() {
    // given parallel runs that start together, and a tool incident after their last usage
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 0, 30, "110");
    first.setToolFlowNodeIds(List.of(TOOL));
    second.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(List.of(), incident(TOOL, 90, "Tool failed"));

    // when the order of the runs changes
    final Result firstResult =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);
    final Result secondResult =
        AgentRunEnrichment.calculate(second, List.of(second, first), processInstance, null, NOW);
    final Result firstReversedResult =
        AgentRunEnrichment.calculate(first, List.of(second, first), processInstance, null, NOW);

    // then
    assertThat(firstResult.toolIncidentCount()).isEqualTo(1L);
    assertThat(secondResult.toolIncidentCount()).isEqualTo(1L);
    assertThat(firstReversedResult.toolIncidentCount()).isEqualTo(1L);
  }

  @Test
  void shouldReadAnErrorCodeThatContainsSpaces() {
    // when / then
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
  void shouldNotGiveAnyRunAnIncidentOnAnAgentElementInstanceThatNoRunHoldsByItsElementId() {
    // given a loop around the agent: the second element instance fails before it creates a run
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 60L), node("110", AGENT, 90, null)),
            incident(AGENT, 95, "input mapping failed"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.failureReasons()).isEmpty();
  }

  @Test
  void shouldGiveAnAgentIncidentToEveryOverlappingRunWhoseElementInstanceWasOpen() {
    // given parallel runs with different starts: the first fails after its last usage
    final AgentRunDto failed = run("1", 0, 50, "100");
    final AgentRunDto other = run("2", 2, 80, "110");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 200L), node("110", AGENT, 2, 90L)),
            incident(AGENT, 55, "x"));
    final List<AgentRunDto> runs = List.of(failed, other);

    // when
    final Result failedResult =
        AgentRunEnrichment.calculate(failed, runs, processInstance, null, NOW);
    final Result otherResult =
        AgentRunEnrichment.calculate(other, runs, processInstance, null, NOW);

    // then the failed run gets it; the open element instance of the other run is the known limit
    assertThat(failedResult.hasIncident()).isTrue();
    assertThat(otherResult.hasIncident()).isTrue();
  }

  @Test
  void shouldNotGiveARunAnAgentIncidentFromAfterItsElementInstanceEnded() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT, 0, 60L)), incident(AGENT, 10_000, "x"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
  }

  @Test
  void shouldTakeTheResolveTimeOfAnIncidentWithoutCreateTime() {
    // given an incident whose CREATED record Optimize does not have
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    final IncidentDto incident = incident(AGENT, 0, "x");
    incident.setCreateTime(null);
    incident.setEndTime(START.plusSeconds(150));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 60L), node("110", AGENT, 120, 180L)), incident);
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
  void shouldGiveAnIncidentWithoutAnyTimeOnlyToASingleRun() {
    // given
    final AgentRunDto first = run("1", 0, 60, "100");
    first.setToolFlowNodeIds(List.of(TOOL));
    final AgentRunDto second = run("2", 120, 180, "110");
    second.setToolFlowNodeIds(List.of(TOOL));
    final IncidentDto agentIncident = incident(AGENT, 0, "x");
    agentIncident.setCreateTime(null);
    final IncidentDto toolIncident = incident(TOOL, 0, "y");
    toolIncident.setCreateTime(null);
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 60L), node("110", AGENT, 120, 180L)),
            agentIncident,
            toolIncident);

    // when
    final Result alone =
        AgentRunEnrichment.calculate(first, List.of(first), processInstance, null, NOW);
    final Result withAnother =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);

    // then
    assertThat(alone.hasIncident()).isTrue();
    assertThat(alone.toolIncidentCount()).isEqualTo(1L);
    assertThat(withAnother.hasIncident()).isFalse();
    assertThat(withAnother.toolIncidentCount()).isZero();
  }

  @Test
  void shouldGiveASingleRunEveryLaterIncidentOfItsTools() {
    // given a failed tool, which reports no usage
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 60L), node("101", TOOL, 60, null)),
            incident(TOOL, 600, "Tool failed"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.toolIncidentCount()).isEqualTo(1L);
  }

  @Test
  void shouldGiveAToolIncidentToTheRunActiveAtItsTime() {
    // given two runs with the tool, one after the other, and an incident while the second is active
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    first.setToolFlowNodeIds(List.of(TOOL));
    second.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(List.of(), incident(TOOL, 150, "Tool failed"));

    // when
    final Result ofFirst =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);
    final Result ofSecond =
        AgentRunEnrichment.calculate(second, List.of(first, second), processInstance, null, NOW);

    // then
    assertThat(ofFirst.toolIncidentCount()).isEqualTo(0L);
    assertThat(ofSecond.toolIncidentCount()).isEqualTo(1L);
  }

  @Test
  void shouldGiveAToolIncidentBetweenRunsToTheRunThatStartedLatestBeforeIt() {
    // given an incident after the first run's last usage and before the second run starts
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    first.setToolFlowNodeIds(List.of(TOOL));
    second.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(List.of(), incident(TOOL, 90, "Tool failed"));

    // when
    final Result ofFirst =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);
    final Result ofSecond =
        AgentRunEnrichment.calculate(second, List.of(first, second), processInstance, null, NOW);

    // then
    assertThat(ofFirst.toolIncidentCount()).isEqualTo(1L);
    assertThat(ofSecond.toolIncidentCount()).isEqualTo(0L);
  }

  @Test
  void shouldGiveAToolIncidentToEveryRunWhenNoRunHasAStart() {
    // given two runs whose start Optimize does not know
    final AgentRunDto first = run("1", 0, 60, "100");
    final AgentRunDto second = run("2", 120, 180, "110");
    first.setStartDate(null);
    second.setStartDate(null);
    first.setToolFlowNodeIds(List.of(TOOL));
    second.setToolFlowNodeIds(List.of(TOOL));
    final ProcessInstanceDto processInstance =
        processInstance(List.of(), incident(TOOL, 600, "Tool failed"));

    // when
    final Result ofFirst =
        AgentRunEnrichment.calculate(first, List.of(first, second), processInstance, null, NOW);
    final Result ofSecond =
        AgentRunEnrichment.calculate(second, List.of(first, second), processInstance, null, NOW);

    // then
    assertThat(ofFirst.toolIncidentCount()).isEqualTo(1L);
    assertThat(ofSecond.toolIncidentCount()).isEqualTo(1L);
  }

  @Test
  void shouldKeepTheErrorVariablesOutOfTheMessage() {
    // given
    final AgentRunDto run = run("1", 0, 60, "100");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT)),
            incident(
                "100",
                30,
                "Request failed | Error variables: {error={code=401,"
                    + " variables={response={body={token=secret}}}}}"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.failureReasons())
        .extracting(FailureReasonDto::getErrorType, FailureReasonDto::getMessage)
        .containsExactly(tuple("401", "Request failed"));
  }

  @Test
  void shouldNotCutAMessageInsideACharacter() {
    // given an emoji, two chars, at the end of the kept part
    final AgentRunDto run = run("1", 0, 60, "100");
    final String message =
        "x".repeat(AgentRunEnrichment.MAX_MESSAGE_LENGTH - 1) + "\uD83D\uDE00 end";
    final ProcessInstanceDto processInstance =
        processInstance(List.of(node("100", AGENT)), incident("100", 30, message));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.failureReasons())
        .singleElement()
        .satisfies(
            reason ->
                assertThat(reason.getMessage())
                    .isEqualTo("x".repeat(AgentRunEnrichment.MAX_MESSAGE_LENGTH - 1)));
  }

  @Test
  void shouldReadNoErrorCodeAfterABraceInAnEarlierValue() {
    // when / then a known limit: the map is printed without escaping, so the brace ends the
    // error object
    assertThat(
            AgentRunEnrichment.errorCode(
                "Failed | Error variables: {error={type=X, message=Unexpected character"
                    + " ('}' ...), code=FAILED_MODEL_CALL}}"))
        .isNull();
  }

  @Test
  void shouldTakeTheProcessOfTheRunAsTheRootWhenTheRecordHasNoRootKey() {
    // given a process instance from before 8.8, whose agent record has the root key -1
    final AgentRunDto run = run("1", 0, 60, "100");
    run.setRootProcessInstanceId("-1");
    final ProcessInstanceDto processInstance = processInstance(List.of(node("100", AGENT)));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.rootProcessDefinitionKey()).isEqualTo(PROCESS);
  }

  @Test
  void shouldNotGiveARunAnIncidentOfItsOwnElementInstanceFromBeforeItsStart() {
    // given an input mapping that failed and was repaired before the agent created its run
    final AgentRunDto run = run("1", 60, 120, "100");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(node("100", AGENT, 0, 120L)),
            incident("100", 30, "input mapping failed"),
            incident(AGENT, 40, "input mapping failed again"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isFalse();
    assertThat(result.failureReasons()).isEmpty();
  }

  @Test
  void shouldTakeTheRunStartForAnElementInstanceWithoutAStartDate() {
    // given an element instance whose ELEMENT_ACTIVATING record Optimize did not import
    final AgentRunDto run = run("1", 0, 60, "100");
    final FlowNodeInstanceDto withoutStart = node("100", AGENT, 0, 120L);
    withoutStart.setStartDate(null);
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(withoutStart),
            incident(AGENT, 90, "failed call"),
            incident(AGENT, 600, "after the element instance ended"));

    // when
    final Result result =
        AgentRunEnrichment.calculate(run, List.of(run), processInstance, null, NOW);

    // then
    assertThat(result.hasIncident()).isTrue();
    assertThat(result.failureReasons())
        .extracting(FailureReasonDto::getMessage)
        .containsExactly("failed call");
  }

  @Test
  void shouldSumTheDurationsOfTheRunsElementInstances() {
    // given -- the run went through the agent element twice, with a user task in between
    final AgentRunDto run = run("1", 0, 600, "100", "102");
    final ProcessInstanceDto processInstance =
        processInstance(
            List.of(
                nodeLasting("100", AGENT, 60_000L),
                nodeLasting("101", "askCustomer", 300_000L),
                nodeLasting("102", AGENT, 45_000L)));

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
        processInstance(
            List.of(nodeLasting("100", AGENT, 60_000L), nodeLasting("101", AGENT, 90_000L)));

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
        processInstance(List.of(node("101", AGENT), nodeLasting("102", AGENT, 30_000L)));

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
        processInstance(
            List.of(nodeLasting("100", AGENT, 60_000L), nodeLasting("100", AGENT, 60_000L)));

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

  /** An element instance that is open from the start of the test on. */
  private static FlowNodeInstanceDto node(final String instanceKey, final String elementId) {
    return node(instanceKey, elementId, 0, null);
  }

  private static FlowNodeInstanceDto node(
      final String instanceKey,
      final String elementId,
      final long startSeconds,
      final Long endSeconds) {
    final FlowNodeInstanceDto node = new FlowNodeInstanceDto();
    node.setFlowNodeInstanceId(instanceKey);
    node.setFlowNodeId(elementId);
    node.setStartDate(START.plusSeconds(startSeconds));
    node.setEndDate(endSeconds == null ? null : START.plusSeconds(endSeconds));
    return node;
  }

  /** An element instance that ended after {@code durationMs}. */
  private static FlowNodeInstanceDto nodeLasting(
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

  private static String failedCallMessage(final String text) {
    return text
        + " | Error variables: {error={code=FAILED_MODEL_CALL,"
        + " type=io.camunda.connector.api.error.ConnectorException, message="
        + text
        + "}}";
  }
}
