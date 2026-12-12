/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.report.interpreter.distributedby.process;

import static io.camunda.optimize.service.db.report.plan.process.ProcessDistributedBy.PROCESS_DISTRIBUTED_BY_AGENT_MODEL;
import static io.camunda.optimize.service.db.report.result.CompositeCommandResult.DistributedByResult.createDistributedByResult;

import co.elastic.clients.elasticsearch._types.aggregations.Aggregate;
import co.elastic.clients.elasticsearch._types.aggregations.Aggregation;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch.core.search.ResponseBody;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.service.db.es.report.interpreter.agentmodel.AgentModelAggregationES;
import io.camunda.optimize.service.db.es.report.interpreter.agentmodel.AgentModelAggregationES.ModelBucket;
import io.camunda.optimize.service.db.es.report.interpreter.view.process.ProcessViewInterpreterFacadeES;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.plan.process.ProcessDistributedBy;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.db.report.result.CompositeCommandResult.DistributedByResult;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Splits agent runs by {@code provider:model}, labelled with the model. When grouped by date, every
 * date bucket lists all models of the date range, with an empty value where a model has no runs.
 */
@Component
@Conditional(ElasticSearchCondition.class)
public class ProcessDistributedByAgentModelInterpreterES
    extends AbstractProcessDistributedByInterpreterES {

  private final ConfigurationService configurationService;
  private final ProcessViewInterpreterFacadeES viewInterpreter;

  public ProcessDistributedByAgentModelInterpreterES(
      final ConfigurationService configurationService,
      final ProcessViewInterpreterFacadeES viewInterpreter) {
    this.configurationService = configurationService;
    this.viewInterpreter = viewInterpreter;
  }

  @Override
  public Set<ProcessDistributedBy> getSupportedDistributedBys() {
    return Set.of(PROCESS_DISTRIBUTED_BY_AGENT_MODEL);
  }

  @Override
  public Map<String, Aggregation.Builder.ContainerBuilder> createAggregations(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context,
      final BoolQuery baseQuery) {
    return AgentModelAggregationES.createAggregation(
        configurationService.getElasticSearchConfiguration().getAggregationBucketLimit(),
        viewInterpreter.createAggregations(context));
  }

  @Override
  public List<DistributedByResult> retrieveResult(
      final ResponseBody<?> response,
      final Map<String, Aggregate> aggregations,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    final List<DistributedByResult> results =
        AgentModelAggregationES.modelBuckets(aggregations).stream()
            .map(
                bucket ->
                    createDistributedByResult(
                        bucket.key(),
                        bucket.label(),
                        viewInterpreter.retrieveResult(response, bucket.aggregations(), context)))
            .collect(Collectors.toList());
    addEmptyResultsForMissingModels(results, context);
    return results;
  }

  @Override
  public void enrichContextWithAllExpectedDistributedByKeys(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context,
      final Map<String, Aggregate> aggregations) {
    context.setAllDistributedByKeysAndLabels(
        AgentModelAggregationES.modelBuckets(aggregations).stream()
            .collect(
                Collectors.toMap(
                    ModelBucket::key, ModelBucket::label, (first, second) -> first, HashMap::new)));
  }

  private void addEmptyResultsForMissingModels(
      final List<DistributedByResult> results,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    final Set<String> presentKeys =
        results.stream().map(DistributedByResult::getKey).collect(Collectors.toSet());
    context.getAllDistributedByKeysAndLabels().entrySet().stream()
        .filter(model -> !presentKeys.contains(model.getKey()))
        .map(
            model ->
                createDistributedByResult(
                    model.getKey(), model.getValue(), viewInterpreter.createEmptyResult(context)))
        .forEach(results::add);
  }

  @Override
  public ProcessViewInterpreterFacadeES getViewInterpreter() {
    return viewInterpreter;
  }
}
