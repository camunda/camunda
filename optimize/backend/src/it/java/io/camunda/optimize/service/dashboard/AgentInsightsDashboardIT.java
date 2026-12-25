/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.dashboard;

import static io.camunda.optimize.AgenticInstanceFixtures.agenticInstanceWithDuration;
import static io.camunda.optimize.AgenticInstanceFixtures.agenticInstanceWithTokens;
import static io.camunda.optimize.AgenticInstanceFixtures.repeat;
import static io.camunda.optimize.AgenticInstanceFixtures.resolvedIncident;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.CACHE_READ_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.CACHE_WRITE_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.DURATION;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.FREQUENCY;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.INPUT_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.OUTPUT_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.REASONING_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.TOOL_CALLS;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.TOTAL_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.AVERAGE;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.PERCENTILE;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.SUM;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.AGENT_INSIGHTS_DASHBOARD_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.AGENT_INVENTORY_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.AGENT_RUN_DURATION_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.INCIDENT_RATE_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.PROCESS_DURATION_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOKENS_BY_MODEL_OVER_TIME_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOKENS_BY_TYPE_OVER_TIME_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOOL_CALLS_HEATMAP_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOP_MODELS_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOTAL_TOKENS_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.VERSION_DURATION_P50_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.VERSION_INCIDENT_RATE_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.VERSION_TOKENS_PER_RUN_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgenticReportFilters.rollingEndDateFilter;
import static io.camunda.optimize.service.util.importing.ZeebeConstants.ZEEBE_DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.ProcessInstanceConstants;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.collection.CollectionEntity;
import io.camunda.optimize.dto.optimize.query.dashboard.tile.DashboardReportTileDto;
import io.camunda.optimize.dto.optimize.query.process.AgentInstanceDto;
import io.camunda.optimize.dto.optimize.query.process.AgentInstanceDto.AgentMetricsDto;
import io.camunda.optimize.dto.optimize.query.report.AdditionalProcessReportEvaluationFilterDto;
import io.camunda.optimize.dto.optimize.query.report.SingleReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.DateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.result.MeasureDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.hyper.HyperMapResultEntryDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.hyper.MapResultEntryDto;
import io.camunda.optimize.dto.optimize.rest.AuthorizedDashboardDefinitionResponseDto;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.reader.DashboardReader;
import io.camunda.optimize.service.db.reader.EntitiesReader;
import io.camunda.optimize.service.db.writer.AgentDefinitionWriter;
import io.camunda.optimize.service.db.writer.AgentRunWriter;
import io.camunda.optimize.service.db.writer.ProcessDefinitionWriter;
import io.camunda.optimize.service.report.ReportEvaluationService;
import io.camunda.optimize.service.util.BpmnModelUtil;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Evaluates the seeded agent insights summary tiles the way Hub does: by report id, with the date
 * range in the evaluate body.
 */
class AgentInsightsDashboardIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final String USER_ID = "testUser";
  private static final long MINUTE_MS = 60_000L;
  private static final long HOUR_MS = 3_600_000L;

  @BeforeEach
  void setUp() {
    setAgenticPhase2Enabled(true);
    // cleanupOptimizeData() wipes the seed after every test
    embeddedOptimizeExtension.getBean(AgentInsightsDashboardService.class).reconcile();
  }

  @AfterEach
  void tearDown() {
    setAgenticPhase2Enabled(false);
  }

  @Test
  void shouldServeDashboardWithOneTilePerReport() {
    // when
    final AuthorizedDashboardDefinitionResponseDto response =
        embeddedOptimizeExtension.getBean(DashboardService.class).getAgentInsightsDashboard();

    // then
    assertThat(response.getDefinitionDto().getId()).isEqualTo(AGENT_INSIGHTS_DASHBOARD_ID);
    assertThat(response.getDefinitionDto().isAgentInsightsDashboard()).isTrue();
    assertThat(response.getDefinitionDto().getTiles())
        .extracting(DashboardReportTileDto::getId, DashboardReportTileDto::getConfiguration)
        .containsExactlyInAnyOrder(
            tuple(TOTAL_TOKENS_REPORT_ID, Map.of("section", "summary", "tile", "totalTokens")),
            tuple(
                PROCESS_DURATION_REPORT_ID,
                Map.of("section", "summary", "tile", "processDuration")),
            tuple(INCIDENT_RATE_REPORT_ID, Map.of("section", "summary", "tile", "incidentRate")),
            tuple(
                TOKENS_BY_MODEL_OVER_TIME_REPORT_ID,
                Map.of("section", "models", "tile", "tokensByModelOverTime")),
            tuple(TOP_MODELS_REPORT_ID, Map.of("section", "models", "tile", "topModels")),
            tuple(
                AGENT_INVENTORY_REPORT_ID,
                Map.of("section", "inventory", "tile", "agentInventory")),
            tuple(
                AGENT_RUN_DURATION_REPORT_ID,
                Map.of("section", "summary", "tile", "agentRunDuration")),
            tuple(
                TOOL_CALLS_HEATMAP_REPORT_ID,
                Map.of("section", "heatmap", "tile", "toolCallsHeatmap")),
            tuple(
                VERSION_TOKENS_PER_RUN_REPORT_ID,
                Map.of("section", "compareVersions", "tile", "versionTokensPerRun")),
            tuple(
                VERSION_DURATION_P50_REPORT_ID,
                Map.of("section", "compareVersions", "tile", "versionDurationP50")),
            tuple(
                VERSION_INCIDENT_RATE_REPORT_ID,
                Map.of("section", "compareVersions", "tile", "versionIncidentRate")),
            tuple(
                TOKENS_BY_TYPE_OVER_TIME_REPORT_ID,
                Map.of("section", "tokens", "tile", "tokensByTypeOverTime")));
  }

  @Test
  void shouldKeepSeededDashboardOutOfUserDashboardCountAndEntityList() {
    // given the dashboard seeded in setUp
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();

    // when
    final long dashboardCount =
        embeddedOptimizeExtension.getBean(DashboardReader.class).getDashboardCount();
    final List<CollectionEntity> entities =
        embeddedOptimizeExtension.getBean(EntitiesReader.class).getAllPrivateEntities();

    // then
    assertThat(dashboardCount).isZero();
    assertThat(entities)
        .extracting(CollectionEntity::getId)
        .doesNotContain(AGENT_INSIGHTS_DASHBOARD_ID);
  }

  @Test
  void shouldSumTokensOfCompletedRunsInTheRange() {
    // given two completed runs in the range, one completed before it, one still running, and one
    // of an agent whose definition is not imported yet
    final String processKey = uniqueKey();
    persistProcessDefinition(processKey);
    persistAgentDefinition(processKey);
    final AgentRunDto runOfUndefinedAgent = completedRun(processKey, 10_000L, 1);
    runOfUndefinedAgent.setAgentId(processKey + ":agent-without-definition");
    persistAgentRuns(
        completedRun(processKey, 1L, 1),
        completedRun(processKey, 3L, 1),
        completedRun(processKey, 100L, 40),
        enrichedRunningRun(processKey, 1000L),
        runOfUndefinedAgent);

    // when
    final List<MeasureDto<?>> measures =
        evaluateMeasures(TOTAL_TOKENS_REPORT_ID, rollingEndDateFilter(30L, DateUnit.DAYS));

    // then the measures Hub shows add up the two runs in the range
    assertThat(measures)
        .extracting(
            MeasureDto::getProperty,
            measure ->
                measure.getAggregationType() == null
                    ? null
                    : measure.getAggregationType().getType(),
            MeasureDto::getData)
        .contains(
            tuple(FREQUENCY, null, 2.0),
            tuple(TOTAL_TOKENS, SUM, 40.0),
            tuple(TOTAL_TOKENS, AVERAGE, 20.0),
            tuple(INPUT_TOKENS, SUM, 16.0),
            tuple(OUTPUT_TOKENS, SUM, 12.0),
            tuple(CACHE_READ_TOKENS, SUM, 8.0),
            tuple(CACHE_WRITE_TOKENS, SUM, 4.0),
            tuple(REASONING_TOKENS, SUM, 4.0));
  }

  @Test
  void shouldSplitTokensOfCompletedRunsInTheRangeByModel() {
    // given runs of two models in the range, one before it, and one still running
    final String processKey = uniqueKey();
    persistProcessDefinition(processKey);
    persistAgentDefinition(processKey);
    persistAgentRuns(
        withModel(completedRun(processKey, 1L, 1), "anthropic", "claude-sonnet-5"),
        withModel(completedRun(processKey, 2L, 1), "openai", "gpt-4o"),
        withModel(completedRun(processKey, 100L, 40), "openai", "gpt-4o"),
        withModel(enrichedRunningRun(processKey, 1000L), "openai", "gpt-4o"));
    final AdditionalProcessReportEvaluationFilterDto lastThirtyDays =
        rollingEndDateFilter(30L, DateUnit.DAYS);
    lastThirtyDays.setGroupByDateUnit(AggregateByDateUnit.WEEK);

    // when
    final List<MeasureDto<?>> topModels = evaluateMeasures(TOP_MODELS_REPORT_ID, lastThirtyDays);
    final List<MeasureDto<?>> overTime =
        evaluateMeasures(TOKENS_BY_MODEL_OVER_TIME_REPORT_ID, lastThirtyDays);

    // then top models sums each token kind per provider:model
    assertThat(topModels)
        .extracting(MeasureDto::getProperty, measure -> mapValues(measure))
        .containsExactlyInAnyOrder(
            tuple(INPUT_TOKENS, Map.of("anthropic:claude-sonnet-5", 4.0, "openai:gpt-4o", 8.0)),
            tuple(OUTPUT_TOKENS, Map.of("anthropic:claude-sonnet-5", 3.0, "openai:gpt-4o", 6.0)),
            tuple(TOTAL_TOKENS, Map.of("anthropic:claude-sonnet-5", 10.0, "openai:gpt-4o", 20.0)),
            tuple(
                CACHE_READ_TOKENS, Map.of("anthropic:claude-sonnet-5", 2.0, "openai:gpt-4o", 4.0)),
            tuple(
                CACHE_WRITE_TOKENS,
                Map.of("anthropic:claude-sonnet-5", 1.0, "openai:gpt-4o", 2.0)));
    // and the weekly buckets add up to the same per-model totals
    assertThat(overTime)
        .singleElement()
        .satisfies(
            measure ->
                assertThat(weeklyTotalsByModel(measure))
                    .isEqualTo(Map.of("anthropic:claude-sonnet-5", 10.0, "openai:gpt-4o", 20.0)));
  }

  @Test
  void shouldSplitTokensOfCompletedRunsInTheRangeByTypeOverTime() {
    // given runs on two days in the range, one before it, and one still running
    final String processKey = uniqueKey();
    persistProcessDefinition(processKey);
    persistAgentDefinition(processKey);
    persistAgentRuns(
        completedRun(processKey, 1L, 1),
        completedRun(processKey, 2L, 10),
        completedRun(processKey, 100L, 40),
        enrichedRunningRun(processKey, 1000L));
    final AdditionalProcessReportEvaluationFilterDto lastThirtyDays =
        rollingEndDateFilter(30L, DateUnit.DAYS);

    // when
    final List<MeasureDto<?>> overTime =
        evaluateMeasures(TOKENS_BY_TYPE_OVER_TIME_REPORT_ID, lastThirtyDays);

    // then the days of each token type add up to its tokens on the total tokens tile
    assertThat(overTime)
        .extracting(
            MeasureDto::getProperty,
            measure -> measure.getAggregationType().getType(),
            measure -> mapValues(measure).values().stream().mapToDouble(value -> value).sum())
        .containsExactly(
            tuple(INPUT_TOKENS, SUM, 12.0),
            tuple(OUTPUT_TOKENS, SUM, 9.0),
            tuple(CACHE_READ_TOKENS, SUM, 6.0),
            tuple(CACHE_WRITE_TOKENS, SUM, 3.0));
    assertThat(evaluateMeasures(TOTAL_TOKENS_REPORT_ID, lastThirtyDays))
        .extracting(
            MeasureDto::getProperty,
            measure ->
                measure.getAggregationType() == null
                    ? null
                    : measure.getAggregationType().getType(),
            MeasureDto::getData)
        .contains(
            tuple(INPUT_TOKENS, SUM, 12.0),
            tuple(OUTPUT_TOKENS, SUM, 9.0),
            tuple(CACHE_READ_TOKENS, SUM, 6.0),
            tuple(CACHE_WRITE_TOKENS, SUM, 3.0));
  }

  @Test
  void shouldReturnNoDaysOverTimeWithoutRuns() {
    // when
    final List<MeasureDto<?>> overTime =
        evaluateMeasures(
            TOKENS_BY_TYPE_OVER_TIME_REPORT_ID, rollingEndDateFilter(30L, DateUnit.DAYS));

    // then every token type is still there, without any day
    assertThat(overTime)
        .extracting(MeasureDto::getProperty, measure -> mapValues(measure))
        .containsExactly(
            tuple(INPUT_TOKENS, Map.of()),
            tuple(OUTPUT_TOKENS, Map.of()),
            tuple(CACHE_READ_TOKENS, Map.of()),
            tuple(CACHE_WRITE_TOKENS, Map.of()));
  }

  @Test
  void shouldReturnPercentileDurationsOfCompletedAgenticInstances() {
    // given agentic instances of one hour and non-agentic instances of ten hours
    final String processKey = uniqueKey();
    persistProcessInstances(
        Stream.concat(
                repeat(3, () -> agenticInstanceWithDuration(processKey, HOUR_MS).build()).stream(),
                repeat(3, () -> completedInstance(processKey).duration(10 * HOUR_MS).build())
                    .stream())
            .toList());

    // when
    final List<MeasureDto<?>> measures =
        evaluateMeasures(PROCESS_DURATION_REPORT_ID, rollingEndDateFilter(30L, DateUnit.DAYS));

    // then
    assertThat(measures)
        .extracting(
            MeasureDto::getProperty,
            measure -> measure.getAggregationType().getType(),
            measure -> measure.getAggregationType().getValue(),
            MeasureDto::getData)
        .containsExactlyInAnyOrder(
            tuple(DURATION, PERCENTILE, 50.0, (double) HOUR_MS),
            tuple(DURATION, PERCENTILE, 95.0, (double) HOUR_MS));
  }

  @Test
  void shouldReturnAverageAndPercentileDurationsOfCompletedRunsInTheRange() {
    // given three runs of a minute in the range, one the enrichment job gave no duration, one
    // still running, and a long one that ended before the range
    final String processKey = uniqueKey();
    persistProcessDefinition(processKey);
    persistAgentDefinition(processKey);
    final AgentRunDto withoutDuration = completedRun(processKey, 1L, 1);
    final AgentRunDto running = enrichedRunningRun(processKey, 1L);
    running.setActiveDurationMs(10 * MINUTE_MS);
    persistAgentRuns(
        withDuration(completedRun(processKey, 1L, 1), MINUTE_MS),
        withDuration(completedRun(processKey, 1L, 2), MINUTE_MS),
        withDuration(completedRun(processKey, 1L, 3), MINUTE_MS),
        withoutDuration,
        running,
        withDuration(completedRun(processKey, 1L, 40), 100 * MINUTE_MS));

    // when
    final List<MeasureDto<?>> measures =
        evaluateMeasures(AGENT_RUN_DURATION_REPORT_ID, rollingEndDateFilter(30L, DateUnit.DAYS));

    // then the run without a duration is left out instead of counted as zero
    assertThat(measures)
        .extracting(
            MeasureDto::getProperty,
            measure -> measure.getAggregationType().getType(),
            measure -> measure.getAggregationType().getValue(),
            MeasureDto::getData)
        .containsExactlyInAnyOrder(
            tuple(DURATION, AVERAGE, null, (double) MINUTE_MS),
            tuple(DURATION, PERCENTILE, 50.0, (double) MINUTE_MS),
            tuple(DURATION, PERCENTILE, 95.0, (double) MINUTE_MS));
  }

  @Test
  void shouldDivideIncidentRateByCompletedAgenticInstancesOnly() {
    // given one agentic instance with an incident, three without, and non-agentic instances
    final String processKey = uniqueKey();
    final List<ProcessInstanceDto> instances = new ArrayList<>();
    instances.add(resolvedIncident(agenticInstanceWithTokens(processKey, 1L, 1L)));
    instances.addAll(repeat(3, () -> agenticInstanceWithTokens(processKey, 1L, 1L).build()));
    instances.addAll(repeat(6, () -> completedInstance(processKey).build()));
    persistProcessInstances(instances);

    // when
    final List<MeasureDto<?>> measures =
        evaluateMeasures(INCIDENT_RATE_REPORT_ID, rollingEndDateFilter(30L, DateUnit.DAYS));

    // then
    assertThat(measures).singleElement().extracting(MeasureDto::getData).isEqualTo(25.0);
  }

  @Test
  void shouldSumToolCallsPerAgentElementOfCompletedAgenticInstancesOfTheSelectedProcess() {
    // given two completed instances with two agents each, a running instance and an instance of
    // another process; the selected process also has an element without an agent
    final String processKey = uniqueKey();
    final String otherProcessKey = uniqueKey();
    // before the instances: storing them adds an empty definition only when there is none, and
    // never replaces the model or flow nodes of an existing one
    persistProcessDefinitionWithAgents(processKey);
    persistProcessInstances(
        List.of(
            withAgents(completedInstance(processKey), Map.of("agentA", 3L, "agentB", 1L)),
            withAgents(completedInstance(processKey), Map.of("agentA", 3L, "agentB", 1L)),
            withAgents(
                completedInstance(processKey)
                    .state(ProcessInstanceConstants.ACTIVE_STATE)
                    .endDate(null)
                    .duration(null),
                Map.of("agentA", 100L)),
            withAgents(completedInstance(otherProcessKey), Map.of("agentA", 100L))));

    // when
    final List<MeasureDto<?>> measures =
        evaluateMeasures(TOOL_CALLS_HEATMAP_REPORT_ID, lastThirtyDaysOf(processKey));

    // then
    assertThat(measures)
        .singleElement()
        .satisfies(
            measure -> {
              assertThat(measure.getProperty()).isEqualTo(TOOL_CALLS);
              assertThat(nonEmptyMapValues(measure))
                  .containsExactlyInAnyOrderEntriesOf(Map.of("agentA", 6.0, "agentB", 2.0));
            });
  }

  @Test
  void shouldHideTheTilesWhenPhase2IsDisabled() {
    // given
    setAgenticPhase2Enabled(false);

    // when / then
    assertThatThrownBy(
            () ->
                evaluateMeasures(TOTAL_TOKENS_REPORT_ID, rollingEndDateFilter(30L, DateUnit.DAYS)))
        .isInstanceOf(NotFoundException.class);
  }

  private List<MeasureDto<?>> evaluateMeasures(
      final String reportId, final AdditionalProcessReportEvaluationFilterDto filters) {
    final List<MeasureDto<?>> measures = new ArrayList<>();
    ((SingleReportEvaluationResult<?>)
            embeddedOptimizeExtension
                .getBean(ReportEvaluationService.class)
                .evaluateSavedReportWithAdditionalFilters(
                    USER_ID, ZoneId.of("UTC"), reportId, filters, null)
                .getEvaluationResult())
        .getCommandEvaluationResults()
        .forEach(result -> measures.addAll(result.getMeasures()));
    return measures;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Double> mapValues(final MeasureDto<?> measure) {
    return ((List<MapResultEntryDto>) measure.getData())
        .stream().collect(Collectors.toMap(MapResultEntryDto::getKey, MapResultEntryDto::getValue));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Double> weeklyTotalsByModel(final MeasureDto<?> measure) {
    return ((List<HyperMapResultEntryDto>) measure.getData())
        .stream()
            .flatMap(bucket -> bucket.getValue().stream())
            // a week without runs of a model lists it with no value
            .filter(entry -> entry.getValue() != null)
            .collect(
                Collectors.toMap(
                    MapResultEntryDto::getKey, MapResultEntryDto::getValue, Double::sum));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Double> nonEmptyMapValues(final MeasureDto<?> measure) {
    return ((List<MapResultEntryDto>) measure.getData())
        .stream()
            .filter(entry -> Objects.nonNull(entry.getValue()))
            .collect(Collectors.toMap(MapResultEntryDto::getKey, MapResultEntryDto::getValue));
  }

  private static AdditionalProcessReportEvaluationFilterDto lastThirtyDaysOf(
      final String processKey) {
    final AdditionalProcessReportEvaluationFilterDto filters =
        rollingEndDateFilter(30L, DateUnit.DAYS);
    final ReportDataDefinitionDto definition = new ReportDataDefinitionDto(processKey);
    definition.setVersions(List.of("1"));
    filters.setDefinitions(List.of(definition));
    return filters;
  }

  /** One agent instance per given agent element, with the given tool calls. */
  private static ProcessInstanceDto withAgents(
      final ProcessInstanceDto.ProcessInstanceDtoBuilder builder,
      final Map<String, Long> toolCallsByElement) {
    return builder
        .agentInstances(
            toolCallsByElement.entrySet().stream()
                .map(
                    entry -> {
                      final AgentMetricsDto metrics = new AgentMetricsDto();
                      metrics.setToolCalls(entry.getValue());
                      final AgentInstanceDto agentInstance = new AgentInstanceDto();
                      agentInstance.setAgentInstanceId(UUID.randomUUID().toString());
                      agentInstance.setFlowNodeId(entry.getKey());
                      agentInstance.setMetrics(metrics);
                      return agentInstance;
                    })
                .toList())
        .build();
  }

  /** Version 1 of a process with the agent elements agentA and agentB and a plain task. */
  private void persistProcessDefinitionWithAgents(final String key) {
    final String bpmnXml =
        Bpmn.convertToString(
            Bpmn.createExecutableProcess(key)
                .startEvent("start")
                .serviceTask("agentA", task -> task.zeebeJobType("agent"))
                .serviceTask("agentB", task -> task.zeebeJobType("agent"))
                .serviceTask("task", task -> task.zeebeJobType("task"))
                .endEvent("end")
                .done());
    persistProcessDefinitions(
        List.of(
            ProcessDefinitionOptimizeDto.builder()
                .id(key + ":1:1")
                .key(key)
                .version("1")
                .name(key)
                .dataSource(new ZeebeDataSourceDto("test-source", 1))
                .tenantId(ZEEBE_DEFAULT_TENANT_ID)
                .bpmn20Xml(bpmnXml)
                .flowNodeData(BpmnModelUtil.extractFlowNodeData(bpmnXml))
                .build()));
  }

  private static AgentRunDto withModel(
      final AgentRunDto run, final String provider, final String model) {
    run.setProvider(provider);
    run.setModel(model);
    return run;
  }

  private void persistProcessDefinition(final String key) {
    embeddedOptimizeExtension
        .getBean(ProcessDefinitionWriter.class)
        .importProcessDefinitions(
            List.of(
                ProcessDefinitionOptimizeDto.builder()
                    .id(key + ":1:1")
                    .key(key)
                    .version("1")
                    .name(key)
                    .dataSource(new ZeebeDataSourceDto("test-source", 1))
                    .tenantId(ZEEBE_DEFAULT_TENANT_ID)
                    .bpmn20Xml("<definitions/>")
                    .build()));
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  /** The agent {@code <key>:agent}, the agent id of the test runs. */
  private void persistAgentDefinition(final String key) {
    final var agentDefinition = new AgentDefinitionDto();
    agentDefinition.setAgentId(key + ":agent");
    agentDefinition.setTenantId(ZEEBE_DEFAULT_TENANT_ID);
    agentDefinition.setProcessDefinitionKey(key);
    agentDefinition.setFlowNodeId("agent");
    agentDefinition.setName("Agent");
    agentDefinition.setAgentType("AI_AGENT_TASK");
    agentDefinition.setProcessDefinitionVersions(List.of("1"));
    embeddedOptimizeExtension
        .getBean(DatabaseClient.class)
        .executeImportRequestsAsBulk(
            "test agent definitions",
            embeddedOptimizeExtension
                .getBean(AgentDefinitionWriter.class)
                .generateAgentDefinitionImports(List.of(agentDefinition)),
            false);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  private void persistAgentRuns(final AgentRunDto... runs) {
    embeddedOptimizeExtension
        .getBean(DatabaseClient.class)
        .executeImportRequestsAsBulk(
            "test agent runs",
            embeddedOptimizeExtension
                .getBean(AgentRunWriter.class)
                .generateAgentRunImports(List.of(runs)),
            false);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
  }

  /**
   * A run with {@code 10 * unit} total tokens: input 4, output 3, cache read 2 and cache write 1
   * parts of it, and reasoning 1 part (inside output), so a wrong field mapping changes the result.
   */
  private static AgentRunDto completedRun(
      final String processKey, final long unit, final int endedDaysAgo) {
    final AgentRunDto run = runningRun(processKey, unit);
    run.setStartDate(OffsetDateTime.now().minusDays(endedDaysAgo).minusHours(1));
    run.setEndDate(OffsetDateTime.now().minusDays(endedDaysAgo));
    // the enrichment job has enriched the run, so the dashboard shows it
    run.setEnrichedAt(run.getEndDate().plusSeconds(10));
    run.setStatus("COMPLETED");
    return run;
  }

  /**
   * A running run with {@code enrichedAt}, so that only the date range of the dashboard leaves it
   * out.
   */
  private static AgentRunDto enrichedRunningRun(final String processKey, final long unit) {
    final AgentRunDto run = runningRun(processKey, unit);
    run.setEnrichedAt(OffsetDateTime.now().minusMinutes(30));
    return run;
  }

  private static AgentRunDto withDuration(final AgentRunDto run, final long durationMs) {
    run.setActiveDurationMs(durationMs);
    return run;
  }

  private static AgentRunDto runningRun(final String processKey, final long unit) {
    final var run = new AgentRunDto();
    run.setAgentInstanceId(UUID.randomUUID().toString());
    run.setAgentId(processKey + ":agent");
    run.setProcessDefinitionKey(processKey);
    run.setProcessDefinitionId(processKey + ":1:1");
    run.setProcessDefinitionVersion("1");
    run.setProcessInstanceId(UUID.randomUUID().toString());
    run.setTenantId(ZEEBE_DEFAULT_TENANT_ID);
    run.setStartDate(OffsetDateTime.now().minusHours(2));
    run.setStatus("ACTIVE");
    run.setTotalTokens(10 * unit);
    run.setInputTokens(4 * unit);
    run.setOutputTokens(3 * unit);
    run.setCacheReadTokens(2 * unit);
    run.setCacheWriteTokens(unit);
    run.setReasoningTokens(unit);
    return run;
  }

  private void setAgenticPhase2Enabled(final boolean enabled) {
    embeddedOptimizeExtension
        .getConfigurationService()
        .getAgenticPhase2Configuration()
        .setEnabled(enabled);
    embeddedOptimizeExtension.reloadConfiguration();
  }

  private static String uniqueKey() {
    return "agent-insights-process-" + UUID.randomUUID();
  }
}
