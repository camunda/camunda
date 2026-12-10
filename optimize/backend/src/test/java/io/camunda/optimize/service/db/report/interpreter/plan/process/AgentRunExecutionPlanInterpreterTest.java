/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.interpreter.plan.process;

import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_CACHE_READ_TOKENS_GROUP_BY_NONE;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_CACHE_WRITE_TOKENS_GROUP_BY_NONE;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_FREQUENCY_GROUP_BY_NONE;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_INPUT_TOKENS_GROUP_BY_NONE;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_INVENTORY;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_OUTPUT_TOKENS_GROUP_BY_NONE;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_REASONING_TOKENS_GROUP_BY_NONE;
import static io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan.AGENT_RUN_TOTAL_TOKENS_GROUP_BY_NONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.CommandEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.DateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.util.ProcessFilterBuilder;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.report.ExecutionContext;
import io.camunda.optimize.service.db.report.MinMaxStatDto;
import io.camunda.optimize.service.db.report.plan.process.ProcessExecutionPlan;
import io.camunda.optimize.service.exceptions.OptimizeValidationException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

class AgentRunExecutionPlanInterpreterTest {

  private final AgentRunExecutionPlanInterpreter interpreter =
      new AgentRunExecutionPlanInterpreter() {
        @Override
        public CommandEvaluationResult<Object> interpret(
            final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
          return null;
        }

        @Override
        public Optional<MinMaxStatDto> getGroupByMinMaxStats(
            final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context) {
          return Optional.empty();
        }
      };

  @Test
  void shouldSupportOnlyTheAgentRunPlans() {
    // when
    final Set<ProcessExecutionPlan> plans = interpreter.getSupportedExecutionPlans();

    // then
    assertThat(plans)
        .containsExactlyInAnyOrder(
            AGENT_RUN_FREQUENCY_GROUP_BY_NONE,
            AGENT_RUN_TOTAL_TOKENS_GROUP_BY_NONE,
            AGENT_RUN_INPUT_TOKENS_GROUP_BY_NONE,
            AGENT_RUN_OUTPUT_TOKENS_GROUP_BY_NONE,
            AGENT_RUN_CACHE_READ_TOKENS_GROUP_BY_NONE,
            AGENT_RUN_CACHE_WRITE_TOKENS_GROUP_BY_NONE,
            AGENT_RUN_REASONING_TOKENS_GROUP_BY_NONE,
            AGENT_RUN_INVENTORY);
  }

  @Test
  void shouldAcceptEndDateAndCompletedFilters() {
    // given
    final ProcessReportDataDto reportData =
        reportWithFilters(
            ProcessFilterBuilder.filter()
                .completedInstancesOnly()
                .add()
                .rollingInstanceEndDate()
                .start(7L, DateUnit.DAYS)
                .add()
                .buildList());

    // when / then
    assertThatCode(() -> AgentRunExecutionPlanInterpreter.validateFilters(reportData))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldRejectFiltersOnFieldsAgentRunsDoNotHave() {
    // given
    final ProcessReportDataDto reportData =
        reportWithFilters(ProcessFilterBuilder.filter().runningInstancesOnly().add().buildList());

    // when / then
    assertThatThrownBy(() -> AgentRunExecutionPlanInterpreter.validateFilters(reportData))
        .isInstanceOf(OptimizeValidationException.class)
        .hasMessageContaining("RunningInstancesOnlyFilterDto");
  }

  @Test
  void shouldReadAgentDefinitionsOnTheTenantsOfEachReportDefinition() {
    // given two versions of one process on different tenants, and a process on a null tenant
    final List<Map<String, Set<String>>> requests = new ArrayList<>();
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(
            definition("process-a", "tenant-1"),
            definition("process-a", "tenant-2"),
            definition("process-b", (String) null));

    // when
    AgentRunExecutionPlanInterpreter.definedAgents(
        tenantIdsByKey -> {
          requests.add(tenantIdsByKey);
          return List.of();
        },
        context);

    // then
    assertThat(requests)
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request).containsOnlyKeys("process-a", "process-b");
              assertThat(request.get("process-a"))
                  .containsExactlyInAnyOrder("tenant-1", "tenant-2");
              assertThat(request.get("process-b")).containsExactly((String) null);
            });
  }

  @Test
  void shouldReadAgentDefinitionsOncePerEvaluation() {
    // given the gate of the search and of the unfiltered count, and the inventory rows, all
    // asking for the definitions within one evaluation
    final List<Map<String, Set<String>>> requests = new ArrayList<>();
    final AgentDefinitionReader reader =
        tenantIdsByKey -> {
          requests.add(tenantIdsByKey);
          return List.of(agentDefinition("process-a:agent", "tenant-1"));
        };
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(definition("process-a", "tenant-1"));

    // when
    AgentRunExecutionPlanInterpreter.definedAgentIdsByTenant(reader, context);
    AgentRunExecutionPlanInterpreter.definedAgentIdsByTenant(reader, context);
    AgentRunExecutionPlanInterpreter.definedAgents(reader, context);

    // then
    assertThat(requests).hasSize(1);
  }

  @Test
  void shouldGroupDefinedAgentIdsByTenant() {
    // when
    final Map<String, List<List<String>>> agentIdsByTenant =
        AgentRunExecutionPlanInterpreter.definedAgentIdsByTenant(
            List.of(
                agentDefinition("process-a:agent-1", "tenant-1"),
                agentDefinition("process-a:agent-2", "tenant-1"),
                agentDefinition("process-a:agent-1", "tenant-2"),
                agentDefinition("process-a:agent-3", null)),
            AgentRunExecutionPlanInterpreter.MAX_TERMS_PER_QUERY);

    // then
    assertThat(agentIdsByTenant).containsOnlyKeys("tenant-1", "tenant-2", null);
    assertThat(agentIdsByTenant.get("tenant-1"))
        .singleElement()
        .asInstanceOf(InstanceOfAssertFactories.LIST)
        .containsExactlyInAnyOrder("process-a:agent-1", "process-a:agent-2");
    assertThat(agentIdsByTenant.get("tenant-2")).containsExactly(List.of("process-a:agent-1"));
    assertThat(agentIdsByTenant.get(null)).containsExactly(List.of("process-a:agent-3"));
  }

  @Test
  void shouldSplitTheAgentIdsOfATenantIntoTermsQueriesOfLimitedSize() {
    // given more agents on one tenant than one terms query may hold
    final List<AgentDefinitionDto> agentDefinitions =
        List.of(
            agentDefinition("p:agent-1", "tenant-1"),
            agentDefinition("p:agent-2", "tenant-1"),
            agentDefinition("p:agent-3", "tenant-1"),
            agentDefinition("p:agent-4", "tenant-1"),
            agentDefinition("p:agent-5", "tenant-1"));

    // when
    final Map<String, List<List<String>>> agentIdsByTenant =
        AgentRunExecutionPlanInterpreter.definedAgentIdsByTenant(agentDefinitions, 2);

    // then every agent is in exactly one list, and no list holds more than two
    final List<List<String>> agentIdLists = agentIdsByTenant.get("tenant-1");
    assertThat(agentIdLists).hasSize(3).allSatisfy(ids -> assertThat(ids).hasSizeLessThan(3));
    assertThat(agentIdLists.stream().flatMap(List::stream))
        .containsExactlyInAnyOrder("p:agent-1", "p:agent-2", "p:agent-3", "p:agent-4", "p:agent-5");
  }

  @Test
  void shouldScopeTheReportToProcessesWithAgentDefinitions() {
    // given every process the user may see, as with no process selected, and only one of them
    // with an agent
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        context(
            definition("agentic", "tenant-1"),
            definition("not-agentic", "tenant-1"),
            definition("also-not-agentic", (String) null));
    final AgentDefinitionReader reader =
        tenantIdsByKey -> List.of(agentDefinition("agentic:agent", "agentic", "tenant-1"));

    // when
    AgentRunExecutionPlanInterpreter.scopeToAgenticProcesses(reader, context);

    // then
    assertThat(context.getReportData().getDefinitions())
        .extracting(ReportDataDefinitionDto::getKey)
        .containsExactly("agentic");
  }

  @Test
  void shouldFindNoDefinedAgentsWhenTheReportHasNoDefinitions() {
    // given
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context = context();

    // when
    final Map<String, List<List<String>>> agentIdsByTenant =
        AgentRunExecutionPlanInterpreter.definedAgentIdsByTenant(
            tenantIdsByKey -> {
              assertThat(tenantIdsByKey).isEmpty();
              return List.of();
            },
            context);

    // then
    assertThat(agentIdsByTenant).isEmpty();
  }

  /** A context that keeps its computed attributes, as the real one does within an evaluation. */
  @SuppressWarnings("unchecked")
  private static ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context(
      final ReportDataDefinitionDto... definitions) {
    final ProcessReportDataDto reportData = new ProcessReportDataDto();
    reportData.setDefinitions(new ArrayList<>(List.of(definitions)));
    final ExecutionContext<ProcessReportDataDto, ProcessExecutionPlan> context =
        mock(ExecutionContext.class);
    final Map<String, Object> attributes = new HashMap<>();
    when(context.getReportData()).thenReturn(reportData);
    when(context.getOrComputeAttribute(anyString(), any()))
        .thenAnswer(
            invocation ->
                attributes.computeIfAbsent(
                    invocation.getArgument(0),
                    key -> ((Supplier<?>) invocation.getArgument(1)).get()));
    return context;
  }

  private static ReportDataDefinitionDto definition(final String key, final String... tenantIds) {
    final ReportDataDefinitionDto definition = new ReportDataDefinitionDto(key);
    definition.setTenantIds(Arrays.asList(tenantIds));
    return definition;
  }

  private static AgentDefinitionDto agentDefinition(final String agentId, final String tenantId) {
    return agentDefinition(agentId, null, tenantId);
  }

  private static AgentDefinitionDto agentDefinition(
      final String agentId, final String processDefinitionKey, final String tenantId) {
    final AgentDefinitionDto agentDefinition = new AgentDefinitionDto();
    agentDefinition.setAgentId(agentId);
    agentDefinition.setProcessDefinitionKey(processDefinitionKey);
    agentDefinition.setTenantId(tenantId);
    return agentDefinition;
  }

  private static ProcessReportDataDto reportWithFilters(final List<ProcessFilterDto<?>> filters) {
    final ProcessReportDataDto reportData = new ProcessReportDataDto();
    reportData.setFilter(filters);
    return reportData;
  }
}
