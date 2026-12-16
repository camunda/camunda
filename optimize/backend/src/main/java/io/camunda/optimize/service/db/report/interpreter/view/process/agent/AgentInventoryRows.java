/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.interpreter.view.process.agent;

import static io.camunda.optimize.dto.optimize.ReportConstants.PAGINATION_DEFAULT_LIMIT;
import static io.camunda.optimize.dto.optimize.ReportConstants.PAGINATION_DEFAULT_OFFSET;
import static io.camunda.optimize.service.db.DatabaseConstants.MAX_RESPONSE_SIZE_LIMIT;

import com.google.common.annotations.VisibleForTesting;
import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.CommandEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.result.raw.RawDataAgentDto;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationDto;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.interpreter.plan.process.AgentRunExecutionPlanInterpreter;
import io.camunda.optimize.service.db.report.interpreter.util.ProcessDefinitionNameResolver;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the rows of the agent inventory report from the runs aggregated per agent, independent of
 * the database. The database interpreters aggregate the runs of every agent, up to {@link
 * #BUCKET_LIMIT} agents, and this class sorts and pages them. The report's instance count is the
 * number of agents rather than the number of runs, so a client can tell how many pages there are.
 */
public final class AgentInventoryRows {

  public static final String AGENT_BUCKETS_AGGREGATION = "agentBuckets";
  public static final String TOTAL_TOKENS_AGGREGATION = "totalTokens";
  public static final String LAST_END_DATE_AGGREGATION = "lastEndDate";
  public static final String UNSPECIFIED_AGENT_TYPE = "UNSPECIFIED";

  /**
   * How many agent buckets the aggregation returns. Every agent is aggregated rather than only the
   * requested page: a terms aggregation sized to the page and ordered by count can drop agents or
   * undercount them on a multi-shard index, while one sized above the number of agents is exact.
   * The limit is the one of Optimize's raw data tables. Above it, the agents with the fewest runs
   * are left out of the report, and a warning is logged.
   */
  public static final int BUCKET_LIMIT = MAX_RESPONSE_SIZE_LIMIT;

  private static final Logger LOG = LoggerFactory.getLogger(AgentInventoryRows.class);
  private static final String AGENT_COUNT_ATTRIBUTE = "agentInventoryAgentCount";

  /**
   * Orders the definitions of one agent across tenants: the highest process version first, then the
   * lowest tenant id, with the default tenant ({@code null}) before any other.
   */
  private static final Comparator<AgentDefinitionDto> HIGHEST_VERSION_THEN_TENANT =
      Comparator.comparingInt(AgentInventoryRows::highestVersion)
          .reversed()
          .thenComparing(
              AgentDefinitionDto::getTenantId, Comparator.nullsFirst(Comparator.naturalOrder()));

  private static final Comparator<AgentRunStats> MOST_RUNS_FIRST =
      Comparator.comparingLong(AgentRunStats::agentInstances)
          .reversed()
          .thenComparing(AgentRunStats::agentId);

  private AgentInventoryRows() {}

  /**
   * Turns the buckets into the rows of the page the report is evaluated for, and keeps the number
   * of agents in the context for {@link #setAgentCountAsInstanceCount}. The agent definitions are
   * only read when the page has rows.
   *
   * @param runsOfOmittedAgents the runs of the agents the aggregation left out, its {@code
   *     sum_other_doc_count}
   */
  public static List<RawDataAgentDto> toPage(
      final List<AgentRunStats> buckets,
      final long runsOfOmittedAgents,
      final AgentDefinitionReader agentDefinitionReader,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    if (runsOfOmittedAgents > 0) {
      LOG.warn(
          "The agent inventory lists only the {} agents with the most runs; {} runs of further"
              + " agents are left out.",
          buckets.size(),
          runsOfOmittedAgents);
    }
    agentCount(context).set(buckets.size());
    final ProcessReportDataDto reportData = context.getReportData();
    return toPage(
        buckets,
        () ->
            agentDefinitionReader.getAgentDefinitions(
                AgentRunExecutionPlanInterpreter.tenantIdsByProcessDefinitionKey(reportData)),
        reportData.getDefinitions(),
        offset(context),
        limit(context));
  }

  /**
   * Sorts the buckets by agent instances, then agent id, and turns them into the rows from {@code
   * offset}, at most {@code limit} of them. Name and agent type come from the agent definition with
   * the highest process version the user may see, the process name from the report's process
   * definitions.
   */
  @VisibleForTesting
  static List<RawDataAgentDto> toPage(
      final List<AgentRunStats> buckets,
      final Supplier<List<AgentDefinitionDto>> agentDefinitions,
      final List<ReportDataDefinitionDto> processDefinitions,
      final int offset,
      final int limit) {
    final List<AgentRunStats> page =
        buckets.stream().sorted(MOST_RUNS_FIRST).skip(offset).limit(limit).toList();
    if (page.isEmpty()) {
      return List.of();
    }
    final Map<String, AgentDefinitionDto> definitionByAgentId =
        highestVersionDefinitions(agentDefinitions.get());
    final Map<String, String> processNames =
        ProcessDefinitionNameResolver.labelsByKey(processDefinitions);
    return page.stream()
        .map(bucket -> toRow(bucket, definitionByAgentId.get(bucket.agentId()), processNames))
        .toList();
  }

  /**
   * Replaces the instance count of an inventory result, the number of runs, with the number of
   * agents that {@link #toPage} found. Results of other agent run reports keep counting runs.
   */
  public static void setAgentCountAsInstanceCount(
      final CommandEvaluationResult<?> result,
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    if (context.getPlan() == ProcessExecutionPlan.AGENT_RUN_INVENTORY) {
      result.setInstanceCount(agentCount(context).get());
    }
  }

  // The plan interpreter sets the instance count but never sees the aggregation, so the count
  // travels from the view interpreter through the evaluation's context.
  private static AtomicLong agentCount(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    return context.getOrComputeAttribute(AGENT_COUNT_ATTRIBUTE, AtomicLong::new);
  }

  private static RawDataAgentDto toRow(
      final AgentRunStats bucket,
      final AgentDefinitionDto definition,
      final Map<String, String> processNames) {
    final RawDataAgentDto row = new RawDataAgentDto();
    row.setAgentId(bucket.agentId());
    if (definition == null) {
      // The gate only counts the runs of agents with a definition, so this only happens when the
      // definition is deleted during the evaluation.
      row.setProcessDefinitionKey(StringUtils.substringBefore(bucket.agentId(), ":"));
      row.setAgentName(bucket.agentId());
      row.setAgentType(UNSPECIFIED_AGENT_TYPE);
    } else {
      row.setProcessDefinitionKey(definition.getProcessDefinitionKey());
      row.setAgentName(
          StringUtils.isBlank(definition.getName())
              ? definition.getFlowNodeId()
              : definition.getName());
      row.setAgentType(
          Objects.requireNonNullElse(definition.getAgentType(), UNSPECIFIED_AGENT_TYPE));
    }
    row.setProcessName(
        processNames.getOrDefault(row.getProcessDefinitionKey(), row.getProcessDefinitionKey()));
    row.setAgentInstances(bucket.agentInstances());
    row.setTotalTokens(Math.round(bucket.totalTokens()));
    row.setAverageTokensPerAgentInstance(bucket.totalTokens() / bucket.agentInstances());
    row.setLastAgentInstanceEndDate(
        bucket.lastEndDate() == null
            ? null
            : OffsetDateTime.ofInstant(bucket.lastEndDate(), ZoneOffset.UTC));
    return row;
  }

  private static Map<String, AgentDefinitionDto> highestVersionDefinitions(
      final List<AgentDefinitionDto> agentDefinitions) {
    final Map<String, AgentDefinitionDto> definitionByAgentId = new HashMap<>();
    agentDefinitions.forEach(
        definition ->
            definitionByAgentId.merge(
                definition.getAgentId(),
                definition,
                (current, candidate) ->
                    HIGHEST_VERSION_THEN_TENANT.compare(candidate, current) < 0
                        ? candidate
                        : current));
    return definitionByAgentId;
  }

  // AgentDefinitionWriter parses every version as an int before storing it.
  private static int highestVersion(final AgentDefinitionDto definition) {
    return definition.getProcessDefinitionVersions().stream()
        .mapToInt(Integer::parseInt)
        .max()
        .orElse(-1);
  }

  private static int offset(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    return context.getPagination().map(PaginationDto::getOffset).orElse(PAGINATION_DEFAULT_OFFSET);
  }

  private static int limit(
      final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
    return context
        .getPagination()
        .map(PaginationDto::getLimit)
        .map(limit -> Math.min(limit, MAX_RESPONSE_SIZE_LIMIT))
        .orElse(PAGINATION_DEFAULT_LIMIT);
  }

  /**
   * The runs of one agent in the report's range.
   *
   * @param lastEndDate the latest end date of the agent's runs, {@code null} if none has one
   */
  public record AgentRunStats(
      String agentId, long agentInstances, double totalTokens, Instant lastEndDate) {

    /**
     * Creates the stats from the values of an agent bucket. The database returns no token sum and
     * no latest end date when none of the runs has a value for them.
     */
    public static AgentRunStats fromBucket(
        final String agentId,
        final long agentInstances,
        final Double totalTokens,
        final Double lastEndDateMillis) {
      return new AgentRunStats(
          agentId,
          agentInstances,
          totalTokens == null ? 0 : totalTokens,
          lastEndDateMillis == null || !Double.isFinite(lastEndDateMillis)
              ? null
              : Instant.ofEpochMilli(lastEndDateMillis.longValue()));
    }
  }
}
