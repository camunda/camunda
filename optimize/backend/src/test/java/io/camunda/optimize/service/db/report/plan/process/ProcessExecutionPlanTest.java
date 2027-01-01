/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.plan.process;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.dto.optimize.query.report.single.ViewProperty;
import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.NoneDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.ProcessReportDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProcessExecutionPlanTest {

  @Test
  void shouldSupportGroupByLimitOnlyForAgenticTotalTokensGroupedByProcessDefinitionKey() {
    // given
    final ProcessExecutionPlan agenticPlan =
        ProcessExecutionPlan.PROCESS_AGENT_TOTAL_TOKENS_GROUP_BY_PROCESS_DEFINITION_KEY;

    // then the agentic top consumers plan opts into server-side top-N limiting
    assertThat(agenticPlan.supportsGroupByLimit()).isTrue();

    // and no other plan does, so pagination stays rejected everywhere else
    assertThat(Arrays.stream(ProcessExecutionPlan.values()))
        .filteredOn(plan -> plan != agenticPlan)
        .allSatisfy(plan -> assertThat(plan.supportsGroupByLimit()).isFalse());
  }

  // A report's plan is looked up by its command key; duplicate keys fail that lookup at startup.
  @Test
  void shouldGiveEveryPlanItsOwnCommandKey() {
    // when
    final List<String> commandKeys =
        Arrays.stream(ProcessExecutionPlan.values())
            .map(ProcessExecutionPlan::getCommandKey)
            .toList();

    // then
    assertThat(commandKeys).doesNotHaveDuplicates();
  }

  @Test
  void shouldMatchAnAgentRunReportSplitByModelToTheSplitPlan() {
    // given
    final ProcessReportDataDto reportData =
        agentRunTokensByEndDate(new AgentModelDistributedByDto());

    // when
    final List<String> commandKeys = reportData.createCommandKeys();

    // then
    assertThat(commandKeys)
        .containsExactly(
            ProcessExecutionPlan.AGENT_RUN_TOTAL_TOKENS_GROUP_BY_END_DATE_BY_AGENT_MODEL
                .getCommandKey());
  }

  @Test
  void shouldMatchAnAgentRunReportOnlyToThePlanWithItsDistribution() {
    // given an agentRun report grouped by end date but not split by model
    final ProcessReportDataDto reportData = agentRunTokensByEndDate(new NoneDistributedByDto());

    // when
    final List<String> commandKeys = reportData.createCommandKeys();

    // then it does not silently evaluate as the split-by-model plan
    assertThat(commandKeys)
        .isNotEmpty()
        .doesNotContain(
            ProcessExecutionPlan.AGENT_RUN_TOTAL_TOKENS_GROUP_BY_END_DATE_BY_AGENT_MODEL
                .getCommandKey());
  }

  @Test
  void shouldMatchAnAgentRunReportOfSeveralTokenTypesToOnePlanPerType() {
    // given
    final ProcessReportDataDto reportData =
        agentRunTokensByEndDate(
            new NoneDistributedByDto(),
            ViewProperty.INPUT_TOKENS,
            ViewProperty.OUTPUT_TOKENS,
            ViewProperty.CACHE_READ_TOKENS,
            ViewProperty.CACHE_WRITE_TOKENS);

    // when
    final List<String> commandKeys = reportData.createCommandKeys();

    // then
    assertThat(commandKeys)
        .containsExactly(
            ProcessExecutionPlan.AGENT_RUN_INPUT_TOKENS_GROUP_BY_END_DATE.getCommandKey(),
            ProcessExecutionPlan.AGENT_RUN_OUTPUT_TOKENS_GROUP_BY_END_DATE.getCommandKey(),
            ProcessExecutionPlan.AGENT_RUN_CACHE_READ_TOKENS_GROUP_BY_END_DATE.getCommandKey(),
            ProcessExecutionPlan.AGENT_RUN_CACHE_WRITE_TOKENS_GROUP_BY_END_DATE.getCommandKey());
  }

  private static ProcessReportDataDto agentRunTokensByEndDate(
      final ProcessReportDistributedByDto<?> distributedBy) {
    return agentRunTokensByEndDate(distributedBy, ViewProperty.TOTAL_TOKENS);
  }

  private static ProcessReportDataDto agentRunTokensByEndDate(
      final ProcessReportDistributedByDto<?> distributedBy, final ViewProperty... properties) {
    final var byEndDate = new EndDateGroupByDto();
    byEndDate.setValue(new DateGroupByValueDto(AggregateByDateUnit.DAY));
    return ProcessReportDataDto.builder()
        .view(new ProcessViewDto(ProcessViewEntity.AGENT_RUN, List.of(properties)))
        .groupBy(byEndDate)
        .distributedBy(distributedBy)
        .build();
  }
}
