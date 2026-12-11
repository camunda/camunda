/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.interpreter.view.process.agent;

import static io.camunda.optimize.service.util.mapper.ObjectMapperFactory.OPTIMIZE_MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.RawDataInstanceDto;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.decision.result.raw.RawDataDecisionInstanceDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.result.raw.RawDataAgentDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.result.raw.RawDataProcessInstanceDto;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationDto;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.interpreter.view.process.agent.AgentInventoryRows.AgentRunStats;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.db.report.result.RawDataCommandResult;
import io.github.netmikey.logunit.api.LogCapturer;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.event.Level;

class AgentInventoryRowsTest {

  private static final OffsetDateTime END_DATE =
      OffsetDateTime.of(2026, 11, 12, 6, 7, 0, 0, ZoneOffset.UTC);

  @RegisterExtension
  private final LogCapturer logs =
      LogCapturer.create().captureForType(AgentInventoryRows.class, Level.WARN);

  @Test
  void shouldFillEveryColumnFromTheRunsAndTheDefinitions() {
    // given
    final List<AgentRunStats> buckets =
        List.of(new AgentRunStats("onboarding:kyc", 4, 1000, END_DATE.toInstant()));
    final List<AgentDefinitionDto> definitions =
        List.of(definition("onboarding", "kyc", "tenant-a", "KYC review agent", "1"));

    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(
            buckets,
            () -> definitions,
            List.of(process("onboarding", "Customer onboarding")),
            0,
            20);

    // then
    assertThat(rows)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getAgentId()).isEqualTo("onboarding:kyc");
              assertThat(row.getAgentName()).isEqualTo("KYC review agent");
              assertThat(row.getAgentType()).isEqualTo("AI_AGENT_TASK");
              assertThat(row.getProcessDefinitionKey()).isEqualTo("onboarding");
              assertThat(row.getProcessName()).isEqualTo("Customer onboarding");
              assertThat(row.getAgentInstances()).isEqualTo(4);
              assertThat(row.getTotalTokens()).isEqualTo(1000);
              assertThat(row.getAverageTokensPerAgentInstance()).isEqualTo(250.0);
              assertThat(row.getLastAgentInstanceEndDate()).isEqualTo(END_DATE);
            });
  }

  @Test
  void shouldRoundTheTokenSumButNotTheAverage() {
    // when
    final List<RawDataAgentDto> rows =
        toPage(List.of(new AgentRunStats("onboarding:kyc", 2, 10.5, null)), List.of());

    // then
    assertThat(rows)
        .extracting(
            RawDataAgentDto::getTotalTokens, RawDataAgentDto::getAverageTokensPerAgentInstance)
        .containsExactly(tuple(11L, 5.25));
  }

  @Test
  void shouldTakeNameAndTypeFromTheDefinitionWithTheHighestVersion() {
    // given the same agent on two tenants, renamed and retyped in tenant B's newer version
    final AgentDefinitionDto tenantA = definition("onboarding", "kyc", "tenant-a", "Old", "1", "2");
    final AgentDefinitionDto tenantB = definition("onboarding", "kyc", "tenant-b", "New", "3");
    tenantB.setAgentType("EXTERNAL_AGENT");

    // when
    final List<RawDataAgentDto> rows =
        toPage(
            List.of(new AgentRunStats("onboarding:kyc", 1, 10, null)), List.of(tenantA, tenantB));

    // then
    assertThat(rows)
        .extracting(RawDataAgentDto::getAgentName, RawDataAgentDto::getAgentType)
        .containsExactly(tuple("New", "EXTERNAL_AGENT"));
  }

  @Test
  void shouldBreakAVersionTieByTheLowestTenantId() {
    // given
    final AgentDefinitionDto tenantB = definition("onboarding", "kyc", "tenant-b", "From B", "1");
    final AgentDefinitionDto tenantA = definition("onboarding", "kyc", "tenant-a", "From A", "1");

    // when
    final List<RawDataAgentDto> rows =
        toPage(
            List.of(new AgentRunStats("onboarding:kyc", 1, 10, null)), List.of(tenantB, tenantA));

    // then
    assertThat(rows).extracting(RawDataAgentDto::getAgentName).containsExactly("From A");
  }

  @Test
  void shouldPreferTheDefaultTenantOnAVersionTie() {
    // given
    final AgentDefinitionDto tenantA = definition("onboarding", "kyc", "tenant-a", "From A", "1");
    final AgentDefinitionDto defaultTenant = definition("onboarding", "kyc", null, "Default", "1");

    // when
    final List<RawDataAgentDto> rows =
        toPage(
            List.of(new AgentRunStats("onboarding:kyc", 1, 10, null)),
            List.of(tenantA, defaultTenant));

    // then
    assertThat(rows).extracting(RawDataAgentDto::getAgentName).containsExactly("Default");
  }

  @Test
  void shouldFallBackToTheElementIdAndProcessKeyWithoutNames() {
    // given an agent definition and a process definition without names
    final AgentDefinitionDto unnamed = definition("onboarding", "kyc", "tenant-a", " ", "1");

    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(
            List.of(new AgentRunStats("onboarding:kyc", 1, 10, null)),
            () -> List.of(unnamed),
            List.of(process("onboarding", null)),
            0,
            20);

    // then
    assertThat(rows)
        .extracting(RawDataAgentDto::getAgentName, RawDataAgentDto::getProcessName)
        .containsExactly(tuple("kyc", "onboarding"));
  }

  @Test
  void shouldMarkADefinitionWithoutAgentTypeAsUnspecified() {
    // given
    final AgentDefinitionDto untyped = definition("onboarding", "kyc", "tenant-a", "KYC", "1");
    untyped.setAgentType(null);

    // when
    final List<RawDataAgentDto> rows =
        toPage(List.of(new AgentRunStats("onboarding:kyc", 1, 10, null)), List.of(untyped));

    // then
    assertThat(rows)
        .extracting(RawDataAgentDto::getAgentType)
        .containsExactly(AgentInventoryRows.UNSPECIFIED_AGENT_TYPE);
  }

  @Test
  void shouldListAnAgentWhoseDefinitionIsGoneByItsId() {
    // given runs of an agent whose definition was deleted during the evaluation
    final List<AgentRunStats> buckets = List.of(new AgentRunStats("onboarding:kyc", 1, 10, null));

    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(
            buckets, List::of, List.of(process("onboarding", "Customer onboarding")), 0, 20);

    // then
    assertThat(rows)
        .extracting(
            RawDataAgentDto::getAgentName,
            RawDataAgentDto::getAgentType,
            RawDataAgentDto::getProcessDefinitionKey,
            RawDataAgentDto::getProcessName)
        .containsExactly(
            tuple(
                "onboarding:kyc",
                AgentInventoryRows.UNSPECIFIED_AGENT_TYPE,
                "onboarding",
                "Customer onboarding"));
  }

  @Test
  void shouldSortByAgentInstancesThenAgentIdBeforePaging() {
    // given buckets in the order the database returns them, not by agent instances
    final List<AgentRunStats> buckets =
        List.of(
            new AgentRunStats("p:c", 10, 0, null),
            new AgentRunStats("p:b", 30, 0, null),
            new AgentRunStats("p:a", 30, 0, null),
            new AgentRunStats("p:d", 20, 0, null));

    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(buckets, List::of, List.of(), 1, 2);

    // then
    assertThat(rows).extracting(RawDataAgentDto::getAgentId).containsExactly("p:b", "p:d");
  }

  @Test
  void shouldNotReadTheDefinitionsForAnEmptyPage() {
    // given
    final List<AgentRunStats> buckets = List.of(new AgentRunStats("p:a", 1, 0, null));
    final AtomicBoolean definitionsRead = new AtomicBoolean();
    final Supplier<List<AgentDefinitionDto>> definitions =
        () -> {
          definitionsRead.set(true);
          return List.of();
        };

    // when the limit is zero or the offset is past the last agent
    final List<RawDataAgentDto> zeroLimit =
        AgentInventoryRows.toPage(buckets, definitions, List.of(), 0, 0);
    final List<RawDataAgentDto> pastTheEnd =
        AgentInventoryRows.toPage(buckets, definitions, List.of(), 1, 20);

    // then
    assertThat(zeroLimit).isEmpty();
    assertThat(pastTheEnd).isEmpty();
    assertThat(definitionsRead).isFalse();
  }

  @Test
  void shouldPagePastTheFirstThousandAgents() {
    // given 1,500 agents and Hub's second page of 1,000
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(ProcessExecutionPlan.AGENT_RUN_INVENTORY, new PaginationDto(1000, 1000));
    final RawDataCommandResult<RawDataAgentDto> result = new RawDataCommandResult<>();

    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(agents(1500), 0, readerOf(List.of()), context);
    AgentInventoryRows.setAgentCountAsInstanceCount(result, context);

    // then the page holds the agents 1,001 to 1,500, and the count tells Hub there are 1,500
    assertThat(rows).hasSize(500);
    assertThat(rows.get(0).getAgentId()).isEqualTo("p:agent-01000");
    assertThat(result.getInstanceCount()).isEqualTo(1500);
  }

  @Test
  void shouldUseTheDefaultPageWithoutPagination() {
    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(
            agents(30),
            0,
            readerOf(List.of()),
            context(ProcessExecutionPlan.AGENT_RUN_INVENTORY, null));

    // then
    assertThat(rows).hasSize(20);
    assertThat(rows.get(0).getAgentId()).isEqualTo("p:agent-00000");
  }

  @Test
  void shouldCapThePageAtTheResponseSizeLimit() {
    // when a page larger than the response size limit is requested
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(
            agents(AgentInventoryRows.BUCKET_LIMIT + 1),
            0,
            readerOf(List.of()),
            context(
                ProcessExecutionPlan.AGENT_RUN_INVENTORY,
                new PaginationDto(2 * AgentInventoryRows.BUCKET_LIMIT, 0)));

    // then
    assertThat(rows).hasSize(AgentInventoryRows.BUCKET_LIMIT);
  }

  @Test
  void shouldCountTheAgentsRatherThanTheRunsOrTheRowsOfThePage() {
    // given three agents with 60 runs, evaluated for a page holding only the last agent
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(ProcessExecutionPlan.AGENT_RUN_INVENTORY, new PaginationDto(1, 2));
    final List<AgentRunStats> buckets =
        List.of(
            new AgentRunStats("p:a", 30, 0, null),
            new AgentRunStats("p:b", 20, 0, null),
            new AgentRunStats("p:c", 10, 0, null));
    final RawDataCommandResult<RawDataAgentDto> result = new RawDataCommandResult<>();
    result.setInstanceCount(60);

    // when
    final List<RawDataAgentDto> rows =
        AgentInventoryRows.toPage(buckets, 0, readerOf(List.of()), context);
    AgentInventoryRows.setAgentCountAsInstanceCount(result, context);

    // then
    assertThat(rows).extracting(RawDataAgentDto::getAgentId).containsExactly("p:c");
    assertThat(result.getInstanceCount()).isEqualTo(3);
    assertThat(logs.getEvents()).isEmpty();
  }

  @Test
  void shouldKeepCountingRunsForTheOtherAgentRunReports() {
    // given
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(ProcessExecutionPlan.AGENT_RUN_TOTAL_TOKENS_GROUP_BY_NONE, null);
    final RawDataCommandResult<RawDataAgentDto> result = new RawDataCommandResult<>();
    result.setInstanceCount(60);

    // when
    AgentInventoryRows.setAgentCountAsInstanceCount(result, context);

    // then
    assertThat(result.getInstanceCount()).isEqualTo(60);
  }

  @Test
  void shouldCountNoAgentsWhenNoRunsWereAggregated() {
    // given an inventory whose search returned no aggregation, so no page was built
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(ProcessExecutionPlan.AGENT_RUN_INVENTORY, null);
    final RawDataCommandResult<RawDataAgentDto> result = new RawDataCommandResult<>();
    result.setInstanceCount(60);

    // when
    AgentInventoryRows.setAgentCountAsInstanceCount(result, context);

    // then
    assertThat(result.getInstanceCount()).isZero();
  }

  @Test
  void shouldWarnWhenTheAggregationLeftAgentsOut() {
    // given
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(ProcessExecutionPlan.AGENT_RUN_INVENTORY, null);

    // when the aggregation reports 5 runs of agents beyond its bucket limit
    AgentInventoryRows.toPage(
        List.of(new AgentRunStats("p:a", 30, 0, null)), 5, readerOf(List.of()), context);

    // then
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage())
                    .isEqualTo(
                        "The agent inventory lists only the 1 agents with the most runs; 5 runs"
                            + " of further agents are left out."));
  }

  @Test
  void shouldReadTheBucketValues() {
    // when
    final AgentRunStats stats =
        AgentRunStats.fromBucket("p:a", 2, 10.0, (double) END_DATE.toInstant().toEpochMilli());

    // then
    assertThat(stats).isEqualTo(new AgentRunStats("p:a", 2, 10.0, END_DATE.toInstant()));
  }

  @Test
  void shouldReadMissingBucketValuesAsNoTokensAndNoEndDate() {
    // when the database returns no token sum, and no latest end date or an infinite one
    final AgentRunStats noValues = AgentRunStats.fromBucket("p:a", 2, null, null);
    final AgentRunStats infiniteEndDate =
        AgentRunStats.fromBucket("p:a", 2, null, Double.NEGATIVE_INFINITY);

    // then
    assertThat(noValues).isEqualTo(new AgentRunStats("p:a", 2, 0, null));
    assertThat(infiniteEndDate).isEqualTo(new AgentRunStats("p:a", 2, 0, null));
  }

  @ParameterizedTest
  @MethodSource("rawDataRows")
  void shouldReadEveryRawDataRowBackAsItsOwnType(final RawDataInstanceDto row) throws Exception {
    // when
    final RawDataInstanceDto readBack =
        OPTIMIZE_MAPPER.readValue(
            OPTIMIZE_MAPPER.writeValueAsString(row), RawDataInstanceDto.class);

    // then the field sets of the subtypes stay distinct enough for Jackson's deduction
    assertThat(readBack).isExactlyInstanceOf(row.getClass());
    assertThat(readBack).usingRecursiveComparison().isEqualTo(row);
  }

  private static Stream<RawDataInstanceDto> rawDataRows() {
    final RawDataProcessInstanceDto processRow = new RawDataProcessInstanceDto();
    processRow.setProcessDefinitionKey("onboarding");
    processRow.setProcessDefinitionId("onboarding:1");
    processRow.setProcessInstanceId("123");
    processRow.setTenantId("tenant-a");
    final RawDataDecisionInstanceDto decisionRow = new RawDataDecisionInstanceDto();
    decisionRow.setDecisionDefinitionKey("risk");
    decisionRow.setDecisionDefinitionId("risk:1");
    decisionRow.setDecisionInstanceId("456");
    decisionRow.setTenantId("tenant-a");
    final RawDataAgentDto agentRow = new RawDataAgentDto();
    agentRow.setAgentId("onboarding:kyc");
    agentRow.setAgentName("KYC review agent");
    agentRow.setAgentType("AI_AGENT_TASK");
    agentRow.setProcessDefinitionKey("onboarding");
    agentRow.setProcessName("Customer onboarding");
    agentRow.setAgentInstances(4);
    agentRow.setTotalTokens(1000);
    agentRow.setAverageTokensPerAgentInstance(250.0);
    agentRow.setLastAgentInstanceEndDate(END_DATE);
    return Stream.of(processRow, decisionRow, agentRow);
  }

  private static List<RawDataAgentDto> toPage(
      final List<AgentRunStats> buckets, final List<AgentDefinitionDto> definitions) {
    return AgentInventoryRows.toPage(buckets, () -> definitions, List.of(), 0, 20);
  }

  /** {@code count} agents with one run fewer each, so they sort by their zero-padded index. */
  private static List<AgentRunStats> agents(final int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> new AgentRunStats("p:agent-%05d".formatted(i), count - i, 0, null))
        .toList();
  }

  private static AgentDefinitionReader readerOf(final List<AgentDefinitionDto> definitions) {
    final AgentDefinitionReader reader = mock(AgentDefinitionReader.class);
    when(reader.getAgentDefinitions(anyMap())).thenReturn(definitions);
    return reader;
  }

  private static AgentDefinitionDto definition(
      final String processKey,
      final String flowNodeId,
      final String tenantId,
      final String name,
      final String... versions) {
    final AgentDefinitionDto definition = new AgentDefinitionDto();
    definition.setAgentId(processKey + ":" + flowNodeId);
    definition.setProcessDefinitionKey(processKey);
    definition.setFlowNodeId(flowNodeId);
    definition.setTenantId(tenantId);
    definition.setName(name);
    definition.setAgentType("AI_AGENT_TASK");
    definition.setProcessDefinitionVersions(List.of(versions));
    return definition;
  }

  private static ReportDataDefinitionDto process(final String key, final String name) {
    final ReportDataDefinitionDto definition = new ReportDataDefinitionDto(key);
    definition.setName(name);
    return definition;
  }

  /** A context that keeps its computed attributes, as the real one does within an evaluation. */
  @SuppressWarnings("unchecked")
  private static ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context(
      final ProcessExecutionPlan plan, final PaginationDto pagination) {
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        mock(ExecutionContext.class);
    final Map<String, Object> attributes = new HashMap<>();
    when(context.getPlan()).thenReturn(plan);
    when(context.getReportData()).thenReturn(new ProcessReportDataDto());
    when(context.getPagination()).thenReturn(Optional.ofNullable(pagination));
    when(context.getOrComputeAttribute(anyString(), any()))
        .thenAnswer(
            invocation ->
                attributes.computeIfAbsent(
                    invocation.getArgument(0),
                    key -> ((Supplier<?>) invocation.getArgument(1)).get()));
    return context;
  }
}
