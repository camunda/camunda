/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.report.interpreter.distributedby.process;

import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.MODEL_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.PROVIDER_AGGREGATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.StringTermsBucket;
import co.elastic.clients.elasticsearch.core.search.ResponseBody;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.service.db.es.report.interpreter.view.process.ProcessViewInterpreterFacadeES;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.db.report.result.CompositeCommandResult.DistributedByResult;
import io.camunda.optimize.service.db.report.result.CompositeCommandResult.ViewResult;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProcessDistributedByAgentModelInterpreterESTest {

  private final ProcessViewInterpreterFacadeES viewInterpreter =
      mock(ProcessViewInterpreterFacadeES.class);
  private final ProcessDistributedByAgentModelInterpreterES underTest =
      new ProcessDistributedByAgentModelInterpreterES(
          mock(ConfigurationService.class), viewInterpreter);
  private final ResponseBody<?> response = mock(ResponseBody.class);
  private final ViewResult runsResult = mock(ViewResult.class);
  private final ViewResult emptyResult = mock(ViewResult.class);
  private ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    context = mock(ExecutionContext.class);
    when(viewInterpreter.retrieveResult(eq(response), anyMap(), any())).thenReturn(runsResult);
    when(viewInterpreter.createEmptyResult(any())).thenReturn(emptyResult);
  }

  @Test
  void shouldAddEmptyResultForEveryModelOfTheRangeWithoutRunsInTheBucket() {
    // given
    when(context.getAllDistributedByKeysAndLabels())
        .thenReturn(Map.of("openai:gpt-4o", "gpt-4o", "anthropic:claude", "claude"));

    // when
    final List<DistributedByResult> results =
        underTest.retrieveResult(response, modelAggregations("openai", "gpt-4o"), context);

    // then
    assertThat(results)
        .extracting(
            DistributedByResult::getKey,
            DistributedByResult::getLabel,
            DistributedByResult::getViewResult)
        .containsExactlyInAnyOrder(
            tuple("openai:gpt-4o", "gpt-4o", runsResult),
            tuple("anthropic:claude", "claude", emptyResult));
  }

  @Test
  void shouldAddNoEmptyResultWhenNotGroupedByDate() {
    // given
    when(context.getAllDistributedByKeysAndLabels()).thenReturn(Map.of());

    // when
    final List<DistributedByResult> results =
        underTest.retrieveResult(response, modelAggregations("openai", "gpt-4o"), context);

    // then
    assertThat(results).extracting(DistributedByResult::getKey).containsExactly("openai:gpt-4o");
  }

  @Test
  void shouldGiveTheContextEveryModelOfTheRange() {
    // when
    underTest.enrichContextWithAllExpectedDistributedByKeys(
        context, modelAggregations("openai", "gpt-4o"));

    // then
    verify(context).setAllDistributedByKeysAndLabels(Map.of("openai:gpt-4o", "gpt-4o"));
  }

  private static Map<String, Aggregate> modelAggregations(
      final String provider, final String model) {
    return Map.of(
        PROVIDER_AGGREGATION,
        terms(bucket(provider, Map.of(MODEL_AGGREGATION, terms(bucket(model, Map.of()))))));
  }

  private static Aggregate terms(final StringTermsBucket... buckets) {
    return Aggregate.of(
        a -> a.sterms(t -> t.buckets(b -> b.array(List.of(buckets))).sumOtherDocCount(0L)));
  }

  private static StringTermsBucket bucket(
      final String key, final Map<String, Aggregate> aggregations) {
    return StringTermsBucket.of(
        b -> b.key(FieldValue.of(key)).docCount(1).aggregations(aggregations));
  }
}
