/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.report.interpreter.plan.process;

import static io.camunda.optimize.dto.optimize.ReportConstants.APPLIED_TO_ALL_DEFINITIONS;
import static io.camunda.optimize.service.db.DatabaseConstants.PROCESS_INSTANCE_MULTI_ALIAS;

import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.service.db.es.builders.OptimizeBoolQueryBuilderES;
import io.camunda.optimize.service.db.es.filter.QueryFilterEnhancerES;
import io.camunda.optimize.service.db.es.report.interpreter.groupby.process.ProcessGroupByInterpreterES;
import io.camunda.optimize.service.db.es.report.interpreter.plan.AbstractExecutionPlanInterpreterES;
import io.camunda.optimize.service.db.es.schema.index.ProcessInstanceIndexES;
import io.camunda.optimize.service.db.reader.ProcessDefinitionReader;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.MinMaxStatDto;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.util.DefinitionQueryUtilES;
import io.camunda.optimize.service.util.InstanceIndexUtil;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public abstract class AbstractProcessExecutionPlanInterpreterES
    extends AbstractExecutionPlanInterpreterES<ProcessReportDataDto, ProcessExecutionPlan>
    implements ProcessExecutionPlanInterpreterES {

  protected abstract ProcessDefinitionReader getProcessDefinitionReader();

  protected abstract QueryFilterEnhancerES<ProcessFilterDto<?>> getQueryFilterEnhancer();

  @Override
  public Optional<MinMaxStatDto> getGroupByMinMaxStats(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    if (getGroupByInterpreter()
        instanceof final ProcessGroupByInterpreterES processGroupByInterpreter) {
      return processGroupByInterpreter.getMinMaxStats(
          context, Query.of(q -> q.bool(getBaseQueryBuilder(context).build())));
    } else {
      return Optional.empty();
    }
  }

  @Override
  public BoolQuery.Builder getBaseQueryBuilder(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    final Map<String, List<ProcessFilterDto<?>>> dateFiltersByDefinition =
        context.getReportData().groupFiltersByDefinitionIdentifier();
    final BoolQuery.Builder multiDefinitionFilterQueryBuilder =
        buildDefinitionBaseQueryForFilters(context, dateFiltersByDefinition);

    getQueryFilterEnhancer()
        .addFilterToQuery(
            multiDefinitionFilterQueryBuilder,
            Stream.concat(
                    dateFiltersByDefinition
                        .getOrDefault(APPLIED_TO_ALL_DEFINITIONS, Collections.emptyList())
                        .stream(),
                    context.getReportData().getAdditionalFiltersForReportType().stream())
                .collect(Collectors.toList()),
            context.getFilterContext());
    return multiDefinitionFilterQueryBuilder;
  }

  @Override
  protected String[] getIndexNames(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    if (context.getReportData().isManagementReport()) {
      getMultiIndexAlias();
    }
    return InstanceIndexUtil.getProcessInstanceIndexAliasNames(context.getReportData());
  }

  @Override
  protected String[] getMultiIndexAlias() {
    return new String[] {PROCESS_INSTANCE_MULTI_ALIAS};
  }

  @Override
  protected BoolQuery.Builder setupUnfilteredBaseQueryBuilder(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    final Map<String, List<ProcessFilterDto<?>>> instanceLevelDateFiltersByDefinitionKey =
        buildBaselineFiltersByDefinition(context);
    final BoolQuery.Builder multiDefinitionFilterQuery =
        buildDefinitionBaseQueryForFilters(context, instanceLevelDateFiltersByDefinitionKey);

    getQueryFilterEnhancer()
        .addFilterToQuery(
            multiDefinitionFilterQuery,
            instanceLevelDateFiltersByDefinitionKey.getOrDefault(
                APPLIED_TO_ALL_DEFINITIONS, Collections.emptyList()),
            context.getFilterContext());
    return multiDefinitionFilterQuery;
  }

  private BoolQuery.Builder buildDefinitionBaseQueryForFilters(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context,
      final Map<String, List<ProcessFilterDto<?>>> filtersByDefinition) {
    if (context.getReportData().getDefinitions().isEmpty()) {
      // The definition clauses are what scope the query to the user's tenants, so an empty list
      // (e.g. the user's tenants hold no data, or every requested key is unknown) must match
      // nothing rather than every tenant's instances.
      return new OptimizeBoolQueryBuilderES().mustNot(m -> m.matchAll(i -> i));
    }
    final BoolQuery.Builder multiDefinitionFilterQuery =
        new OptimizeBoolQueryBuilderES().minimumShouldMatch("1");
    context
        .getReportData()
        .getDefinitions()
        .forEach(
            definitionDto -> {
              final BoolQuery.Builder definitionQueryBuilder = createDefinitionQuery(definitionDto);
              getQueryFilterEnhancer()
                  .addFilterToQuery(
                      definitionQueryBuilder,
                      filtersByDefinition.getOrDefault(
                          definitionDto.getIdentifier(), Collections.emptyList()),
                      context.getFilterContext());
              multiDefinitionFilterQuery.should(s -> s.bool(definitionQueryBuilder.build()));
            });
    return multiDefinitionFilterQuery;
  }

  /**
   * Scopes the query to one report definition: its key, versions and tenants, read from the process
   * instance index fields. A subclass that queries another index must override this, or the scoping
   * silently runs on process instance field names.
   */
  protected BoolQuery.Builder createDefinitionQuery(final ReportDataDefinitionDto definitionDto) {
    return DefinitionQueryUtilES.createDefinitionQuery(
        definitionDto.getKey(),
        definitionDto.getVersions(),
        definitionDto.getTenantIds(),
        new ProcessInstanceIndexES(definitionDto.getKey()),
        getProcessDefinitionReader()::getLatestVersionToKey);
  }
}
