/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.report.interpreter.groupby.process.date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.NoneDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.ProcessReportDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.VariableDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.service.db.es.filter.AgentRunQueryFilterEnhancerES;
import io.camunda.optimize.service.db.es.filter.ProcessQueryFilterEnhancerES;
import io.camunda.optimize.service.db.es.report.interpreter.distributedby.process.ProcessDistributedByInterpreterFacadeES;
import io.camunda.optimize.service.db.es.report.service.DateAggregationServiceES;
import io.camunda.optimize.service.db.es.report.service.MinMaxStatsServiceES;
import io.camunda.optimize.service.db.filter.FilterContext;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.MinMaxStatDto;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

// Date grouping adds a range-wide split aggregation next to the date buckets only for the splits
// that list every key in each bucket: variables for process instances, models for agent runs.
class ProcessGroupByInstanceDateSiblingAggregationTest {

  private static final String DATE_AGGREGATION = "byDate";
  private static final String SPLIT_AGGREGATION = "bySplit";

  private final DateAggregationServiceES dateAggregationService =
      mock(DateAggregationServiceES.class);
  private final MinMaxStatsServiceES minMaxStatsService = mock(MinMaxStatsServiceES.class);
  private final ProcessDistributedByInterpreterFacadeES distributedByInterpreter =
      mock(ProcessDistributedByInterpreterFacadeES.class);

  @BeforeEach
  void setUp() {
    when(minMaxStatsService.getMinMaxDateRange(any(), any(), any(), any()))
        .thenReturn(new MinMaxStatDto(0, 1));
    when(distributedByInterpreter.createAggregations(any(), any()))
        .thenAnswer(
            invocation ->
                new HashMap<>(
                    Map.of(
                        SPLIT_AGGREGATION,
                        new Aggregation.Builder().terms(t -> t.field("split")))));
    when(dateAggregationService.createProcessInstanceDateAggregation(any()))
        .thenAnswer(
            invocation ->
                Optional.of(
                    new HashMap<>(
                        Map.of(
                            DATE_AGGREGATION,
                            new Aggregation.Builder().dateHistogram(d -> d.field("date"))))));
  }

  @Test
  void shouldAddRangeWideModelSplitWhenGroupingAgentRunsByDate() {
    assertThat(dateSubAggregations(agentRuns(), new AgentModelDistributedByDto()))
        .containsOnlyKeys(SPLIT_AGGREGATION);
  }

  @Test
  void shouldAddNoRangeWideSplitWhenAgentRunsAreNotSplitByModel() {
    assertThat(dateSubAggregations(agentRuns(), new NoneDistributedByDto())).isEmpty();
  }

  @Test
  void shouldAddRangeWideVariableSplitWhenGroupingProcessInstancesByDate() {
    assertThat(dateSubAggregations(processInstances(), new VariableDistributedByDto()))
        .containsOnlyKeys(SPLIT_AGGREGATION);
  }

  @Test
  void shouldAddNoRangeWideModelSplitWhenGroupingProcessInstancesByDate() {
    assertThat(dateSubAggregations(processInstances(), new AgentModelDistributedByDto())).isEmpty();
  }

  @SuppressWarnings("unchecked")
  private Map<String, Aggregation> dateSubAggregations(
      final AbstractProcessGroupByProcessInstanceDateInterpreterES underTest,
      final ProcessReportDistributedByDto<?> distributedBy) {
    final ProcessReportDataDto reportData = new ProcessReportDataDto();
    final EndDateGroupByDto groupBy = new EndDateGroupByDto();
    groupBy.setValue(new DateGroupByValueDto(AggregateByDateUnit.DAY));
    reportData.setGroupBy(groupBy);
    reportData.setDistributedBy(distributedBy);
    reportData.setFilter(List.of());
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        mock(ExecutionContext.class);
    when(context.getReportData()).thenReturn(reportData);
    when(context.getTimezone()).thenReturn(ZoneOffset.UTC);
    when(context.getFilterContext())
        .thenReturn(FilterContext.builder().timezone(ZoneOffset.UTC).build());

    final Map<String, Aggregation.Builder.ContainerBuilder> aggregations =
        underTest.createAggregation(BoolQuery.of(b -> b), context);

    assertThat(aggregations).containsOnlyKeys(DATE_AGGREGATION);
    return aggregations.get(DATE_AGGREGATION).build().aggregations();
  }

  private ProcessGroupByAgentRunEndDateInterpreterES agentRuns() {
    return new ProcessGroupByAgentRunEndDateInterpreterES(
        null,
        dateAggregationService,
        minMaxStatsService,
        mock(AgentRunQueryFilterEnhancerES.class),
        distributedByInterpreter,
        null);
  }

  private ProcessGroupByProcessInstanceEndDateInterpreterES processInstances() {
    return new ProcessGroupByProcessInstanceEndDateInterpreterES(
        null,
        dateAggregationService,
        minMaxStatsService,
        mock(ProcessQueryFilterEnhancerES.class),
        distributedByInterpreter,
        null);
  }
}
