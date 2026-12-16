/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.report.interpreter.view.process.agent;

import static io.camunda.optimize.service.db.report.interpreter.view.process.agent.AgentInventoryRows.AGENT_BUCKETS_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.view.process.agent.AgentInventoryRows.LAST_END_DATE_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.view.process.agent.AgentInventoryRows.TOTAL_TOKENS_AGGREGATION;
import static io.camunda.optimize.service.db.report.plan.process.ProcessView.PROCESS_VIEW_AGENT_RUN_RAW_DATA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.RawDataInstanceDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.result.raw.RawDataAgentDto;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.interpreter.view.process.agent.AgentInventoryRows;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.db.report.result.RawDataCommandResult;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.github.netmikey.logunit.api.LogCapturer;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.opensearch.client.opensearch._types.aggregations.Aggregate;
import org.opensearch.client.opensearch._types.aggregations.Aggregation;
import org.opensearch.client.opensearch._types.aggregations.StringTermsBucket;
import org.opensearch.client.opensearch._types.aggregations.TermsAggregation;
import org.opensearch.client.opensearch._types.query_dsl.MatchAllQuery;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.slf4j.event.Level;

class ProcessViewAgentInventoryInterpreterOSTest {

  private static final OffsetDateTime END_DATE =
      OffsetDateTime.of(2026, 11, 12, 6, 7, 0, 0, ZoneOffset.UTC);

  @RegisterExtension
  private final LogCapturer logs =
      LogCapturer.create().captureForType(AgentInventoryRows.class, Level.WARN);

  private final AgentDefinitionReader agentDefinitionReader = mock(AgentDefinitionReader.class);
  private final ProcessViewAgentInventoryInterpreterOS interpreter =
      new ProcessViewAgentInventoryInterpreterOS(agentDefinitionReader);

  @Test
  void shouldSupportOnlyTheAgentRunRawDataView() {
    // when / then
    assertThat(interpreter.getSupportedViews()).containsExactly(PROCESS_VIEW_AGENT_RUN_RAW_DATA);
  }

  @Test
  void shouldAggregateTheRunsOfEveryAgentWithTheirTokensAndLastEndDate() {
    // when
    final Aggregation agents =
        interpreter
            .createAggregations(AgentInterpreterTestSupport.contextWith())
            .get(AGENT_BUCKETS_AGGREGATION);

    // then
    final TermsAggregation terms = agents.terms();
    assertThat(terms.field()).isEqualTo(AgentRunIndex.AGENT_ID);
    assertThat(terms.size()).isEqualTo(AgentInventoryRows.BUCKET_LIMIT);
    assertThat(agents.aggregations().get(TOTAL_TOKENS_AGGREGATION).sum().field())
        .isEqualTo(AgentRunIndex.TOTAL_TOKENS);
    assertThat(agents.aggregations().get(LAST_END_DATE_AGGREGATION).max().field())
        .isEqualTo(AgentRunIndex.END_DATE);
  }

  @Test
  void shouldNotFetchAnyRunDocuments() {
    // given
    final SearchRequest.Builder searchRequest = new SearchRequest.Builder().from(20).size(10);

    // when
    interpreter.adjustSearchRequest(
        searchRequest,
        new MatchAllQuery.Builder().build().toQuery(),
        AgentInterpreterTestSupport.contextWith());

    // then
    final SearchRequest request = searchRequest.build();
    assertThat(request.from()).isZero();
    assertThat(request.size()).isZero();
  }

  @Test
  void shouldTurnEachAgentBucketIntoARowNamedByItsDefinition() {
    // given
    final AgentDefinitionDto definition = new AgentDefinitionDto();
    definition.setAgentId("onboarding:kyc");
    definition.setProcessDefinitionKey("onboarding");
    definition.setFlowNodeId("kyc");
    definition.setName("KYC review agent");
    definition.setAgentType("AI_AGENT_TASK");
    definition.setProcessDefinitionVersions(List.of("1"));
    when(agentDefinitionReader.getAgentDefinitions(anyMap())).thenReturn(List.of(definition));

    // when
    final List<? extends RawDataInstanceDto> rows =
        interpreter
            .retrieveResult(
                null,
                Map.of(AGENT_BUCKETS_AGGREGATION, agents(bucket("onboarding:kyc", 4, 1000.0))),
                AgentInterpreterTestSupport.contextWith())
            .getRawData();

    // then
    assertThat(rows)
        .map(RawDataAgentDto.class::cast)
        .extracting(
            RawDataAgentDto::getAgentId,
            RawDataAgentDto::getAgentName,
            RawDataAgentDto::getAgentInstances,
            RawDataAgentDto::getTotalTokens,
            RawDataAgentDto::getLastAgentInstanceEndDate)
        .containsExactly(tuple("onboarding:kyc", "KYC review agent", 4L, 1000L, END_DATE));
  }

  @Test
  void shouldCountAnAgentWithoutTokensAsZeroTokens() {
    // given
    when(agentDefinitionReader.getAgentDefinitions(anyMap())).thenReturn(List.of());
    final Aggregate agentWithoutTokens =
        agents(
            StringTermsBucket.of(
                b ->
                    b.key("onboarding:kyc")
                        .docCount(1)
                        .aggregations(
                            Map.of(
                                TOTAL_TOKENS_AGGREGATION,
                                Aggregate.of(a -> a.sum(s -> s.value(null))),
                                LAST_END_DATE_AGGREGATION,
                                Aggregate.of(a -> a.max(m -> m.value(null)))))));

    // when
    final List<? extends RawDataInstanceDto> rows =
        interpreter
            .retrieveResult(
                null,
                Map.of(AGENT_BUCKETS_AGGREGATION, agentWithoutTokens),
                AgentInterpreterTestSupport.contextWith())
            .getRawData();

    // then
    assertThat(rows)
        .map(RawDataAgentDto.class::cast)
        .extracting(RawDataAgentDto::getTotalTokens, RawDataAgentDto::getLastAgentInstanceEndDate)
        .containsExactly(tuple(0L, null));
  }

  @Test
  void shouldCountTheAgentsAndWarnAboutTheRunsOfAgentsLeftOut() {
    // given an aggregation that left out the agents of 7 runs
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        AgentInterpreterTestSupport.contextWith();
    when(context.getPlan()).thenReturn(ProcessExecutionPlan.AGENT_RUN_INVENTORY);
    final RawDataCommandResult<RawDataAgentDto> result = new RawDataCommandResult<>();
    result.setInstanceCount(37);

    // when
    interpreter.retrieveResult(
        null,
        Map.of(
            AGENT_BUCKETS_AGGREGATION,
            agentsLeavingOut(7, bucket("p:a", 20, 0.0), bucket("p:b", 10, 0.0))),
        context);
    AgentInventoryRows.setAgentCountAsInstanceCount(result, context);

    // then
    assertThat(result.getInstanceCount()).isEqualTo(2);
    logs.assertContains("7 runs of further agents are left out");
  }

  @Test
  void shouldReturnNoRowsWithoutTheAgentAggregation() {
    // when
    final List<? extends RawDataInstanceDto> rows =
        interpreter
            .retrieveResult(null, Map.of(), AgentInterpreterTestSupport.contextWith())
            .getRawData();

    // then
    assertThat(rows).isEmpty();
    verifyNoInteractions(agentDefinitionReader);
  }

  private static Aggregate agents(final StringTermsBucket... buckets) {
    return agentsLeavingOut(0, buckets);
  }

  private static Aggregate agentsLeavingOut(
      final long runsOfOmittedAgents, final StringTermsBucket... buckets) {
    return Aggregate.of(
        a ->
            a.sterms(
                t ->
                    t.sumOtherDocCount(runsOfOmittedAgents)
                        .docCountErrorUpperBound(0L)
                        .buckets(b -> b.array(List.of(buckets)))));
  }

  private static StringTermsBucket bucket(
      final String agentId, final long runs, final double totalTokens) {
    return StringTermsBucket.of(
        b ->
            b.key(agentId)
                .docCount(runs)
                .aggregations(
                    Map.of(
                        TOTAL_TOKENS_AGGREGATION,
                        Aggregate.of(a -> a.sum(s -> s.value(totalTokens))),
                        LAST_END_DATE_AGGREGATION,
                        Aggregate.of(
                            a ->
                                a.max(
                                    m -> m.value((double) END_DATE.toInstant().toEpochMilli()))))));
  }
}
