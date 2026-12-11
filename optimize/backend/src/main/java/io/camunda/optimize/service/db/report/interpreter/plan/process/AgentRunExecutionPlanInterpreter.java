/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.interpreter.plan.process;

import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toSet;

import com.google.common.collect.Lists;
import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.CompletedInstancesOnlyFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.InstanceEndDateFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.exceptions.OptimizeValidationException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Evaluates the agentRun views against the agent run index, one document per agent run. The run
 * index uses the process instance field names for the definition, tenant and end date, so the
 * process definition scoping and the instance end date filters apply to it unchanged.
 *
 * <p>A run counts only when its agent definition is imported on the run's tenant, as a process
 * instance counts only when its process definition is imported. Definitions and runs are imported
 * from separate record streams, so a run can arrive first; until its definition follows, the run
 * has no name or agent type and is left out of every agentRun report.
 */
public interface AgentRunExecutionPlanInterpreter extends ProcessExecutionPlanInterpreter {

  List<Class<? extends ProcessFilterDto<?>>> SUPPORTED_FILTERS =
      List.of(InstanceEndDateFilterDto.class, CompletedInstancesOnlyFilterDto.class);

  /**
   * The most agent ids the gate puts in one terms query: Elasticsearch and OpenSearch reject a
   * terms query with more values than {@code index.max_terms_count}, 65,536 by default.
   */
  int MAX_TERMS_PER_QUERY = 65_536;

  String DEFINED_AGENTS_ATTRIBUTE = "agentRunDefinedAgents";
  String DEFINED_AGENT_IDS_BY_TENANT_ATTRIBUTE = "agentRunDefinedAgentIdsByTenant";

  @Override
  default Set<ProcessExecutionPlan> getSupportedExecutionPlans() {
    return Arrays.stream(ProcessExecutionPlan.values())
        .filter(
            plan -> plan.getView().getProcessViewDto().getEntity() == ProcessViewEntity.AGENT_RUN)
        .collect(toSet());
  }

  /** Other process filters read fields that agent runs do not have, so they are rejected. */
  static void validateFilters(final ProcessReportDataDto reportData) {
    validateFilters(reportData.getFilter());
  }

  static void validateFilters(final List<ProcessFilterDto<?>> filters) {
    filters.stream()
        .filter(filter -> !SUPPORTED_FILTERS.contains(filter.getClass()))
        .findFirst()
        .ifPresent(
            filter -> {
              throw new OptimizeValidationException(
                  String.format(
                      "The filter [%s] is not supported for agentRun views. Supported filters: "
                          + "instanceEndDate, completedInstancesOnly.",
                      filter.getClass().getSimpleName()));
            });
  }

  /**
   * The agent definitions in the report's scope. The search, the unfiltered count and the inventory
   * rows all need them, so they are read once per evaluation.
   */
  static List<AgentDefinitionDto> definedAgents(
      final AgentDefinitionReader agentDefinitionReader,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    return context.getOrComputeAttribute(
        DEFINED_AGENTS_ATTRIBUTE,
        () ->
            agentDefinitionReader.getAgentDefinitions(
                tenantIdsByProcessDefinitionKey(context.getReportData())));
  }

  /**
   * Drops the report's process definitions that have no agent definition in scope. With no process
   * selected, the report holds every process the user may see, agentic or not, and each one adds
   * clauses to the run query: OpenSearch rejects a query with more than 1,024 clauses by default
   * ({@code indices.query.bool.max_clause_count}), which a few hundred processes reach. The gate
   * leaves the runs of the dropped processes out anyway: an agent id starts with the id of its
   * process ({@code processId:elementId}), so no defined agent can match their runs. The report
   * data of the evaluation result lists only the processes kept.
   */
  static void scopeToAgenticProcesses(
      final AgentDefinitionReader agentDefinitionReader,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    final Set<String> agenticProcessKeys =
        definedAgents(agentDefinitionReader, context).stream()
            .map(AgentDefinitionDto::getProcessDefinitionKey)
            .collect(toSet());
    final ProcessReportDataDto reportData = context.getReportData();
    reportData.setDefinitions(
        reportData.getDefinitions().stream()
            .filter(definition -> agenticProcessKeys.contains(definition.getKey()))
            .collect(toCollection(ArrayList::new)));
  }

  /**
   * The ids of the agents with an imported definition in the report's scope, per tenant, in lists
   * of at most {@link #MAX_TERMS_PER_QUERY}. A {@code null} key holds the definitions without a
   * tenant.
   */
  static Map<String, List<List<String>>> definedAgentIdsByTenant(
      final AgentDefinitionReader agentDefinitionReader,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    // Read outside the computation below: the context's attribute map refuses a nested computation.
    final List<AgentDefinitionDto> agentDefinitions = definedAgents(agentDefinitionReader, context);
    return context.getOrComputeAttribute(
        DEFINED_AGENT_IDS_BY_TENANT_ATTRIBUTE,
        () -> definedAgentIdsByTenant(agentDefinitions, MAX_TERMS_PER_QUERY));
  }

  static Map<String, List<List<String>>> definedAgentIdsByTenant(
      final List<AgentDefinitionDto> agentDefinitions, final int maxTermsPerQuery) {
    final Map<String, Set<String>> agentIdsByTenant = new HashMap<>();
    agentDefinitions.forEach(
        agentDefinition ->
            agentIdsByTenant
                .computeIfAbsent(agentDefinition.getTenantId(), tenantId -> new HashSet<>())
                .add(agentDefinition.getAgentId()));
    final Map<String, List<List<String>>> agentIdListsByTenant = new HashMap<>();
    agentIdsByTenant.forEach(
        (tenantId, agentIds) ->
            agentIdListsByTenant.put(
                tenantId, Lists.partition(new ArrayList<>(agentIds), maxTermsPerQuery)));
    return agentIdListsByTenant;
  }

  /** The tenants the report is scoped to, per process definition key. */
  static Map<String, Set<String>> tenantIdsByProcessDefinitionKey(
      final ProcessReportDataDto reportData) {
    final Map<String, Set<String>> tenantIdsByProcessDefinitionKey = new HashMap<>();
    for (final ReportDataDefinitionDto definition : reportData.getDefinitions()) {
      if (definition.getKey() != null) {
        tenantIdsByProcessDefinitionKey
            .computeIfAbsent(definition.getKey(), key -> new HashSet<>())
            .addAll(Optional.ofNullable(definition.getTenantIds()).orElse(List.of()));
      }
    }
    return tenantIdsByProcessDefinitionKey;
  }
}
