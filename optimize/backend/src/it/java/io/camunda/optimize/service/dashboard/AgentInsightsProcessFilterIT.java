/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.dashboard;

import static io.camunda.optimize.AgenticInstanceFixtures.agenticInstance;
import static io.camunda.optimize.AgenticInstanceFixtures.repeat;
import static io.camunda.optimize.AgenticInstanceFixtures.resolvedIncident;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.DURATION;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.FREQUENCY;
import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.TOTAL_TOKENS;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.PERCENTILE;
import static io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType.SUM;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.AGENT_INVENTORY_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.INCIDENT_RATE_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.PROCESS_DURATION_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOKENS_BY_MODEL_OVER_TIME_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOKENS_BY_TYPE_OVER_TIME_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOP_MODELS_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.TOTAL_TOKENS_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.VERSION_DURATION_P50_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.VERSION_INCIDENT_RATE_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgentInsightsDashboardService.VERSION_TOKENS_PER_RUN_REPORT_ID;
import static io.camunda.optimize.service.dashboard.AgenticReportFilters.rollingEndDateFilter;
import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_DATA_SOURCE;
import static io.camunda.optimize.service.util.importing.ZeebeConstants.ZEEBE_DEFAULT_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.ProcessInstanceDto;
import io.camunda.optimize.dto.optimize.TenantDto;
import io.camunda.optimize.dto.optimize.datasource.ZeebeDataSourceDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentDefinitionDto;
import io.camunda.optimize.dto.optimize.query.agent.AgentRunDto;
import io.camunda.optimize.dto.optimize.query.report.AdditionalProcessReportEvaluationFilterDto;
import io.camunda.optimize.dto.optimize.query.report.CommandEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.SingleReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.ViewProperty;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.date.DateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.result.raw.RawDataAgentDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.MeasureDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.hyper.HyperMapResultEntryDto;
import io.camunda.optimize.dto.optimize.query.report.single.result.hyper.MapResultEntryDto;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationDto;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.writer.AgentDefinitionWriter;
import io.camunda.optimize.service.db.writer.AgentRunWriter;
import io.camunda.optimize.service.report.ReportEvaluationService;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.util.tenant.CamundaCCSMTenantAuthorizationService;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Hub's process and version dropdowns send the selection as {@code definitions} in the evaluate
 * body of every agent insights tile. Each tile must then count only that process and those
 * versions.
 */
class AgentInsightsProcessFilterIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final String USER_ID = "testUser";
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
  void shouldOnlyCountAgentRunsOfTheSelectedProcessAndVersion() {
    // given runs of two versions of the selected process, and of another process
    final String selectedKey = uniqueKey();
    final String otherKey = uniqueKey();
    persistAgenticProcess(selectedKey, "1", "2");
    persistAgenticProcess(otherKey, "1");
    persistAgentRuns(
        completedRun(selectedKey, "1", 1L),
        completedRun(selectedKey, "2", 2L),
        completedRun(otherKey, "1", 4L));
    final AdditionalProcessReportEvaluationFilterDto selection =
        lastThirtyDaysOf(selectedKey, List.of("1"));

    // when
    final List<MeasureDto<?>> totalTokens = evaluateMeasures(TOTAL_TOKENS_REPORT_ID, selection);
    final List<MeasureDto<?>> topModels = evaluateMeasures(TOP_MODELS_REPORT_ID, selection);
    final List<MeasureDto<?>> overTime =
        evaluateMeasures(TOKENS_BY_MODEL_OVER_TIME_REPORT_ID, selection);
    final List<MeasureDto<?>> tokensByType =
        evaluateMeasures(TOKENS_BY_TYPE_OVER_TIME_REPORT_ID, selection);
    final List<RawDataAgentDto> inventory = inventoryRows(selection);

    // then every agent run tile counts only the run of version 1 of the selected process
    assertThat(totalTokens)
        .filteredOn(measure -> measure.getProperty() == FREQUENCY)
        .singleElement()
        .extracting(MeasureDto::getData)
        .isEqualTo(1.0);
    assertThat(totalTokens)
        .filteredOn(measure -> isSumOf(measure, TOTAL_TOKENS))
        .singleElement()
        .extracting(MeasureDto::getData)
        .isEqualTo(10.0);
    assertThat(topModels)
        .filteredOn(measure -> isSumOf(measure, TOTAL_TOKENS))
        .singleElement()
        .extracting(AgentInsightsProcessFilterIT::sumOfMap)
        .isEqualTo(10.0);
    assertThat(overTime).singleElement().extracting(this::sumOfHyperMap).isEqualTo(10.0);
    assertThat(tokensByType)
        .extracting(AgentInsightsProcessFilterIT::sumOfMap)
        .containsExactly(4.0, 3.0, 2.0, 1.0);
    assertThat(inventory)
        .extracting(RawDataAgentDto::getAgentId, RawDataAgentDto::getAgentInstances)
        .containsExactly(tuple(selectedKey + ":agent", 1L));
  }

  @Test
  void shouldCountEveryVersionWhenNoVersionIsSelected() {
    // given runs of two versions of the selected process, and of another process
    final String selectedKey = uniqueKey();
    final String otherKey = uniqueKey();
    persistAgenticProcess(selectedKey, "1", "2");
    persistAgenticProcess(otherKey, "1");
    persistAgentRuns(
        completedRun(selectedKey, "1", 1L),
        completedRun(selectedKey, "2", 2L),
        completedRun(otherKey, "1", 4L));

    // when
    final List<MeasureDto<?>> totalTokens =
        evaluateMeasures(TOTAL_TOKENS_REPORT_ID, lastThirtyDaysOf(selectedKey, List.of()));

    // then
    assertThat(totalTokens)
        .filteredOn(measure -> isSumOf(measure, TOTAL_TOKENS))
        .singleElement()
        .extracting(MeasureDto::getData)
        .isEqualTo(30.0);
  }

  @Test
  void shouldOnlyCountProcessInstancesOfTheSelectedProcessAndVersion() {
    // given one-hour instances of the selected version, with one incident in four, and longer
    // instances, all with incidents, of another version and of another process
    final String selectedKey = uniqueKey();
    final String otherKey = uniqueKey();
    final List<ProcessInstanceDto> instances = new ArrayList<>();
    instances.add(resolvedIncident(agenticInstance(selectedKey, "1", 1L, 1L).duration(HOUR_MS)));
    instances.addAll(
        repeat(3, () -> agenticInstance(selectedKey, "1", 1L, 1L).duration(HOUR_MS).build()));
    instances.addAll(
        repeat(
            4,
            () ->
                resolvedIncident(agenticInstance(selectedKey, "2", 1L, 1L).duration(5 * HOUR_MS))));
    instances.addAll(
        repeat(
            4,
            () -> resolvedIncident(agenticInstance(otherKey, "1", 1L, 1L).duration(10 * HOUR_MS))));
    persistProcessInstances(instances);
    final AdditionalProcessReportEvaluationFilterDto selection =
        lastThirtyDaysOf(selectedKey, List.of("1"));

    // when
    final List<MeasureDto<?>> duration = evaluateMeasures(PROCESS_DURATION_REPORT_ID, selection);
    final List<MeasureDto<?>> incidentRate = evaluateMeasures(INCIDENT_RATE_REPORT_ID, selection);

    // then
    assertThat(duration)
        .extracting(
            MeasureDto::getProperty,
            measure -> measure.getAggregationType().getType(),
            MeasureDto::getData)
        .containsExactlyInAnyOrder(
            tuple(DURATION, PERCENTILE, (double) HOUR_MS),
            tuple(DURATION, PERCENTILE, (double) HOUR_MS));
    assertThat(incidentRate).singleElement().extracting(MeasureDto::getData).isEqualTo(25.0);
  }

  @Test
  void shouldReturnTokensPerAgentInstanceOfEachVersionOfTheSelectedProcess() {
    // given two runs of version 1, one of version 2, and a run of another process
    final String selectedKey = uniqueKey();
    final String otherKey = uniqueKey();
    persistAgenticProcess(selectedKey, "1", "2");
    persistAgenticProcess(otherKey, "1");
    persistAgentRuns(
        completedRun(selectedKey, "1", 1L),
        completedRun(selectedKey, "1", 3L),
        completedRun(selectedKey, "2", 5L),
        completedRun(otherKey, "1", 100L));

    // when
    final List<MeasureDto<?>> measures =
        evaluateMeasures(
            VERSION_TOKENS_PER_RUN_REPORT_ID, lastThirtyDaysOf(selectedKey, List.of()));

    // then each version averages the total tokens of its own runs
    assertThat(measures)
        .singleElement()
        .extracting(AgentInsightsProcessFilterIT::mapValues)
        .isEqualTo(Map.of("1", 20.0, "2", 50.0));
  }

  @Test
  void shouldMatchTheProcessTilesWhenOnlyThatVersionIsSelected() {
    // given version 1 with one-hour instances, one incident in four and two non-agentic
    // instances; version 2 with five-hour instances that all had an incident; and another process
    final String selectedKey = uniqueKey();
    final String otherKey = uniqueKey();
    final List<ProcessInstanceDto> instances = new ArrayList<>();
    instances.add(resolvedIncident(agenticInstance(selectedKey, "1", 1L, 1L).duration(HOUR_MS)));
    instances.addAll(
        repeat(3, () -> agenticInstance(selectedKey, "1", 1L, 1L).duration(HOUR_MS).build()));
    instances.addAll(
        repeat(2, () -> completedInstance(selectedKey).duration(10 * HOUR_MS).build()));
    instances.addAll(
        repeat(
            2,
            () ->
                resolvedIncident(agenticInstance(selectedKey, "2", 1L, 1L).duration(5 * HOUR_MS))));
    instances.addAll(
        repeat(
            4,
            () -> resolvedIncident(agenticInstance(otherKey, "1", 1L, 1L).duration(10 * HOUR_MS))));
    persistProcessInstances(instances);
    final AdditionalProcessReportEvaluationFilterDto allVersions =
        lastThirtyDaysOf(selectedKey, List.of());
    final AdditionalProcessReportEvaluationFilterDto onlyVersionTwo =
        lastThirtyDaysOf(selectedKey, List.of("2"));

    // when
    final List<MeasureDto<?>> durationByVersion =
        evaluateMeasures(VERSION_DURATION_P50_REPORT_ID, allVersions);
    final List<MeasureDto<?>> incidentRateByVersion =
        evaluateMeasures(VERSION_INCIDENT_RATE_REPORT_ID, allVersions);
    final List<MeasureDto<?>> durationOfVersionTwo =
        evaluateMeasures(PROCESS_DURATION_REPORT_ID, onlyVersionTwo);
    final List<MeasureDto<?>> incidentRateOfVersionTwo =
        evaluateMeasures(INCIDENT_RATE_REPORT_ID, onlyVersionTwo);

    // then every version is divided by its own completed agentic instances only
    assertThat(durationByVersion)
        .singleElement()
        .extracting(AgentInsightsProcessFilterIT::mapValues)
        .isEqualTo(Map.of("1", (double) HOUR_MS, "2", 5.0 * HOUR_MS));
    assertThat(incidentRateByVersion)
        .singleElement()
        .extracting(AgentInsightsProcessFilterIT::mapValues)
        .isEqualTo(Map.of("1", 25.0, "2", 100.0));
    // and a version's row is what the process tiles show with only that version selected
    assertThat(durationOfVersionTwo)
        .filteredOn(measure -> measure.getAggregationType().getValue() == 50.0)
        .singleElement()
        .extracting(MeasureDto::getData)
        .isEqualTo(mapValues(durationByVersion.get(0)).get("2"));
    assertThat(incidentRateOfVersionTwo)
        .singleElement()
        .extracting(MeasureDto::getData)
        .isEqualTo(mapValues(incidentRateByVersion.get(0)).get("2"));
  }

  @Test
  void shouldRejectAProcessOnATenantTheUserMayNotSee() {
    // given a process that only exists on a tenant the user is not authorized for
    final String hiddenTenant = "tenant-hidden-" + UUID.randomUUID();
    final String hiddenKey = uniqueKey();
    persistAgenticProcessOnTenant(hiddenKey, hiddenTenant, "1");
    final AgentRunDto run = completedRun(hiddenKey, "1", 1L);
    run.setTenantId(hiddenTenant);
    persistAgentRuns(run);

    // when / then
    assertThatThrownBy(
            () ->
                withUserAuthorizedFor(
                    List.of(ZEEBE_DEFAULT_TENANT_ID),
                    userId ->
                        evaluateMeasures(
                            userId,
                            TOTAL_TOKENS_REPORT_ID,
                            lastThirtyDaysOf(hiddenKey, List.of()))))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void shouldReturnNoDataForAProcessThatDoesNotExist() {
    // given runs of an existing process
    final String existingKey = uniqueKey();
    persistAgenticProcess(existingKey, "1");
    persistAgentRuns(completedRun(existingKey, "1", 1L));

    // when
    final List<MeasureDto<?>> totalTokens =
        evaluateMeasures(TOTAL_TOKENS_REPORT_ID, lastThirtyDaysOf(uniqueKey(), List.of()));

    // then
    assertThat(totalTokens)
        .filteredOn(measure -> measure.getProperty() == FREQUENCY)
        .singleElement()
        .extracting(MeasureDto::getData)
        .isEqualTo(0.0);
  }

  private static AdditionalProcessReportEvaluationFilterDto lastThirtyDaysOf(
      final String processKey, final List<String> versions) {
    final AdditionalProcessReportEvaluationFilterDto filters =
        rollingEndDateFilter(30L, DateUnit.DAYS);
    final var definition = new ReportDataDefinitionDto(processKey);
    definition.setVersions(versions);
    filters.setDefinitions(List.of(definition));
    return filters;
  }

  private static boolean isSumOf(final MeasureDto<?> measure, final ViewProperty property) {
    return measure.getProperty() == property
        && measure.getAggregationType() != null
        && measure.getAggregationType().getType() == SUM;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Double> mapValues(final MeasureDto<?> measure) {
    return ((List<MapResultEntryDto>) measure.getData())
        .stream().collect(Collectors.toMap(MapResultEntryDto::getKey, MapResultEntryDto::getValue));
  }

  @SuppressWarnings("unchecked")
  private static double sumOfMap(final MeasureDto<?> measure) {
    return ((List<MapResultEntryDto>) measure.getData())
        .stream().mapToDouble(MapResultEntryDto::getValue).sum();
  }

  @SuppressWarnings("unchecked")
  private double sumOfHyperMap(final MeasureDto<?> measure) {
    return ((List<HyperMapResultEntryDto>) measure.getData())
        .stream()
            .flatMap(bucket -> bucket.getValue().stream())
            .mapToDouble(entry -> Optional.ofNullable(entry.getValue()).orElse(0.0))
            .sum();
  }

  private List<MeasureDto<?>> evaluateMeasures(
      final String reportId, final AdditionalProcessReportEvaluationFilterDto filters) {
    return evaluateMeasures(USER_ID, reportId, filters);
  }

  private List<MeasureDto<?>> evaluateMeasures(
      final String userId,
      final String reportId,
      final AdditionalProcessReportEvaluationFilterDto filters) {
    final List<MeasureDto<?>> measures = new ArrayList<>();
    evaluate(userId, reportId, filters, null)
        .getCommandEvaluationResults()
        .forEach(result -> measures.addAll(result.getMeasures()));
    return measures;
  }

  @SuppressWarnings("unchecked")
  private List<RawDataAgentDto> inventoryRows(
      final AdditionalProcessReportEvaluationFilterDto filters) {
    final CommandEvaluationResult<?> result =
        evaluate(USER_ID, AGENT_INVENTORY_REPORT_ID, filters, new PaginationDto(1000, 0))
            .getFirstCommandResult();
    return (List<RawDataAgentDto>) result.getFirstMeasureData();
  }

  private SingleReportEvaluationResult<?> evaluate(
      final String userId,
      final String reportId,
      final AdditionalProcessReportEvaluationFilterDto filters,
      final PaginationDto pagination) {
    return (SingleReportEvaluationResult<?>)
        embeddedOptimizeExtension
            .getBean(ReportEvaluationService.class)
            .evaluateSavedReportWithAdditionalFilters(
                userId, ZoneId.of("UTC"), reportId, filters, pagination)
            .getEvaluationResult();
  }

  private void persistAgenticProcess(final String key, final String... versions) {
    persistAgenticProcessOnTenant(key, ZEEBE_DEFAULT_TENANT_ID, versions);
  }

  /** The given versions of a process with one agent, {@code <key>:agent}, on the given tenant. */
  private void persistAgenticProcessOnTenant(
      final String key, final String tenantId, final String... versions) {
    persistProcessDefinitions(
        Stream.of(versions)
            .map(
                version ->
                    ProcessDefinitionOptimizeDto.builder()
                        .id(key + ":" + version + ":" + tenantId)
                        .key(key)
                        .version(version)
                        .name(key)
                        .dataSource(new ZeebeDataSourceDto("test-source", 1))
                        .tenantId(tenantId)
                        .bpmn20Xml("<definitions/>")
                        .build())
            .toList());
    final var agentDefinition = new AgentDefinitionDto();
    agentDefinition.setAgentId(key + ":agent");
    agentDefinition.setTenantId(tenantId);
    agentDefinition.setProcessDefinitionKey(key);
    agentDefinition.setFlowNodeId("agent");
    agentDefinition.setName("Agent");
    agentDefinition.setAgentType("AI_AGENT_TASK");
    agentDefinition.setProcessDefinitionVersions(List.of(versions));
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

  /** A run of the agent {@code <key>:agent} with {@code 10 * unit} total tokens. */
  private static AgentRunDto completedRun(
      final String processKey, final String version, final long unit) {
    final var run = new AgentRunDto();
    run.setAgentInstanceId(UUID.randomUUID().toString());
    run.setAgentId(processKey + ":agent");
    run.setProcessDefinitionKey(processKey);
    run.setProcessDefinitionId(processKey + ":" + version + ":1");
    run.setProcessDefinitionVersion(version);
    run.setProcessInstanceId(UUID.randomUUID().toString());
    run.setTenantId(ZEEBE_DEFAULT_TENANT_ID);
    run.setStartDate(OffsetDateTime.now().minusHours(2));
    run.setEndDate(OffsetDateTime.now().minusHours(1));
    // the enrichment job has enriched the run, so the dashboard shows it
    run.setEnrichedAt(run.getEndDate().plusSeconds(10));
    run.setStatus("COMPLETED");
    run.setProvider("anthropic");
    run.setModel("claude-sonnet-5");
    run.setTotalTokens(10 * unit);
    run.setInputTokens(4 * unit);
    run.setOutputTokens(3 * unit);
    run.setCacheReadTokens(2 * unit);
    run.setCacheWriteTokens(unit);
    run.setReasoningTokens(unit);
    return run;
  }

  /**
   * Tenant authorizations come from Identity through {@link CCSMTokenService}; it is swapped on the
   * shared authorization service for the call instead of replaced as a bean, which would start a
   * second Spring context.
   */
  private <T> T withUserAuthorizedFor(
      final List<String> tenantIds, final Function<String, T> callAsUser) {
    final CamundaCCSMTenantAuthorizationService tenantAuthorizationService =
        embeddedOptimizeExtension.getBean(CamundaCCSMTenantAuthorizationService.class);
    final Object originalTokenService =
        ReflectionTestUtils.getField(tenantAuthorizationService, "ccsmTokenService");
    // a new user per call, because authorized tenants are cached per user
    final String userId = "user-" + UUID.randomUUID();
    final String token = "token-" + userId;
    final CCSMTokenService tokenService = mock(CCSMTokenService.class);
    when(tokenService.getCurrentUserIdFromAuthToken()).thenReturn(Optional.of(userId));
    when(tokenService.getCurrentUserAuthToken()).thenReturn(Optional.of(token));
    when(tokenService.getAuthorizedTenantsFromToken(token))
        .thenReturn(
            tenantIds.stream()
                .map(tenantId -> new TenantDto(tenantId, tenantId, ZEEBE_DATA_SOURCE))
                .toList());
    embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(true);
    ReflectionTestUtils.setField(tenantAuthorizationService, "ccsmTokenService", tokenService);
    try {
      return callAsUser.apply(userId);
    } finally {
      ReflectionTestUtils.setField(
          tenantAuthorizationService, "ccsmTokenService", originalTokenService);
      embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(false);
    }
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
