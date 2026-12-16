/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.report.interpreter.groupby.process;

import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.MODEL_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.PROVIDER_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.service.db.os.report.interpreter.RawResult;
import io.camunda.optimize.service.db.os.report.interpreter.distributedby.process.ProcessDistributedByInterpreterFacadeOS;
import io.camunda.optimize.service.db.os.report.interpreter.view.process.ProcessViewInterpreterFacadeOS;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.db.report.result.CompositeCommandResult;
import io.camunda.optimize.service.db.report.result.CompositeCommandResult.DistributedByResult;
import io.camunda.optimize.service.db.report.result.CompositeCommandResult.GroupByResult;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch._types.aggregations.Aggregate;
import org.opensearch.client.opensearch._types.aggregations.StringTermsBucket;
import org.opensearch.client.opensearch.core.SearchResponse;

class ProcessGroupByAgentModelInterpreterOSTest {

  private final ProcessDistributedByInterpreterFacadeOS distributedByInterpreter =
      mock(ProcessDistributedByInterpreterFacadeOS.class);
  private final ProcessGroupByAgentModelInterpreterOS underTest =
      new ProcessGroupByAgentModelInterpreterOS(
          mock(ConfigurationService.class),
          distributedByInterpreter,
          mock(ProcessViewInterpreterFacadeOS.class));

  @Test
  @SuppressWarnings("unchecked")
  void shouldGroupByModelKeyLabelledWithModelInBucketOrder() {
    // given
    final Map<String, Aggregate> claudeAggregations = Map.of("view", sum(1));
    final SearchResponse<RawResult> response = mock(SearchResponse.class);
    when(response.aggregations())
        .thenReturn(
            Map.of(
                PROVIDER_AGGREGATION,
                terms(
                    bucket(
                        "anthropic",
                        Map.of(MODEL_AGGREGATION, terms(bucket("claude", claudeAggregations)))),
                    bucket(UNKNOWN, Map.of(MODEL_AGGREGATION, terms(bucket(UNKNOWN, Map.of())))))));
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        mock(ExecutionContext.class);
    final List<DistributedByResult> claudeDistributions = List.of(mock(DistributedByResult.class));
    when(distributedByInterpreter.retrieveResult(eq(response), any(), eq(context)))
        .thenReturn(List.of());
    when(distributedByInterpreter.retrieveResult(response, claudeAggregations, context))
        .thenReturn(claudeDistributions);
    final CompositeCommandResult result = mock(CompositeCommandResult.class);

    // when
    underTest.addQueryResult(result, response, context);

    // then
    final ArgumentCaptor<List<GroupByResult>> groups = ArgumentCaptor.forClass(List.class);
    verify(result).setGroups(groups.capture());
    assertThat(groups.getValue())
        .extracting(GroupByResult::getKey, GroupByResult::getLabel)
        .containsExactly(tuple("anthropic:claude", "claude"), tuple("unknown:unknown", UNKNOWN));
    assertThat(groups.getValue().get(0).getDistributions()).isEqualTo(claudeDistributions);
  }

  private static Aggregate terms(final StringTermsBucket... buckets) {
    return Aggregate.of(
        a ->
            a.sterms(
                t ->
                    t.buckets(b -> b.array(List.of(buckets)))
                        .sumOtherDocCount(0L)
                        .docCountErrorUpperBound(0L)));
  }

  private static StringTermsBucket bucket(
      final String key, final Map<String, Aggregate> aggregations) {
    return StringTermsBucket.of(b -> b.key(key).docCount(1).aggregations(aggregations));
  }

  private static Aggregate sum(final double value) {
    return Aggregate.of(a -> a.sum(s -> s.value(value)));
  }
}
