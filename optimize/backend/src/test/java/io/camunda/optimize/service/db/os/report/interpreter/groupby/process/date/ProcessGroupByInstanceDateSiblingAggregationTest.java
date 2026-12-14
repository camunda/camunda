/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.report.interpreter.groupby.process.date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.NoneDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.ProcessReportDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.VariableDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.service.db.filter.FilterContext;
import io.camunda.optimize.service.db.os.report.filter.AgentRunQueryFilterEnhancerOS;
import io.camunda.optimize.service.db.os.report.filter.ProcessQueryFilterEnhancerOS;
import io.camunda.optimize.service.db.os.report.interpreter.distributedby.process.ProcessDistributedByInterpreterFacadeOS;
import io.camunda.optimize.service.db.os.report.service.DateAggregationServiceOS;
import io.camunda.optimize.service.db.os.report.service.MinMaxStatsServiceOS;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.MinMaxStatDto;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch._types.aggregations.Aggregation;
import org.opensearch.client.opensearch._types.query_dsl.Query;

// Date grouping adds a range-wide split aggregation next to the date buckets only for the splits
// that list every key in each bucket: variables for process instances, models for agent runs.
class ProcessGroupByInstanceDateSiblingAggregationTest {

  private static final String DATE_AGGREGATION = "byDate";
  private static final String SPLIT_AGGREGATION = "bySplit";

  private final DateAggregationServiceOS dateAggregationService =
      mock(DateAggregationServiceOS.class);
  private final MinMaxStatsServiceOS minMaxStatsService = mock(MinMaxStatsServiceOS.class);
  private final ProcessDistributedByInterpreterFacadeOS distributedByInterpreter =
      mock(ProcessDistributedByInterpreterFacadeOS.class);

  @BeforeEach
  void setUp() {
    when(minMaxStatsService.getMinMaxDateRange(any(), any(), any(), any()))
        .thenReturn(new MinMaxStatDto(0, 1));
    when(distributedByInterpreter.createAggregations(any(), any()))
        .thenReturn(Map.of(SPLIT_AGGREGATION, Aggregation.of(a -> a.terms(t -> t.field("split")))));
    when(dateAggregationService.createProcessInstanceDateAggregation(any()))
        .thenReturn(
            Optional.of(
                Pair.of(
                    DATE_AGGREGATION, Aggregation.of(a -> a.dateHistogram(d -> d.field("date"))))));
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
      final AbstractProcessGroupByProcessInstanceDateInterpreterOS underTest,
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

    final Map<String, Aggregation> aggregations =
        underTest.createAggregation(Query.of(q -> q.matchAll(m -> m)), context);

    assertThat(aggregations).containsOnlyKeys(DATE_AGGREGATION);
    return aggregations.get(DATE_AGGREGATION).aggregations();
  }

  private ProcessGroupByAgentRunEndDateInterpreterOS agentRuns() {
    return new ProcessGroupByAgentRunEndDateInterpreterOS(
        null,
        dateAggregationService,
        minMaxStatsService,
        mock(AgentRunQueryFilterEnhancerOS.class),
        distributedByInterpreter,
        null);
  }

  private ProcessGroupByProcessInstanceEndDateInterpreterOS processInstances() {
    return new ProcessGroupByProcessInstanceEndDateInterpreterOS(
        null,
        dateAggregationService,
        minMaxStatsService,
        mock(ProcessQueryFilterEnhancerOS.class),
        distributedByInterpreter,
        null);
  }
}
