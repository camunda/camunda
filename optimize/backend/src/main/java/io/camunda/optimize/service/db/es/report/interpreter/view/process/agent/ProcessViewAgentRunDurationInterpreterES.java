/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.report.interpreter.view.process.agent;

import static io.camunda.optimize.service.db.report.plan.process.ProcessView.PROCESS_VIEW_AGENT_RUN_DURATION;

import io.camunda.optimize.service.db.report.plan.process.ProcessView;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import io.camunda.optimize.service.util.configuration.condition.ElasticSearchCondition;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Aggregates the duration of agent runs, which enrichment stores as the sum of the durations of
 * each run's element instances. Runs without a duration are left out of the aggregation.
 */
@Component
@Conditional(ElasticSearchCondition.class)
public class ProcessViewAgentRunDurationInterpreterES
    extends AbstractProcessViewAgentMetricInterpreterES {

  @Override
  public Set<ProcessView> getSupportedViews() {
    return Set.of(PROCESS_VIEW_AGENT_RUN_DURATION);
  }

  @Override
  protected String getAggregationFieldName() {
    return AgentRunIndex.ACTIVE_DURATION_MS;
  }
}
