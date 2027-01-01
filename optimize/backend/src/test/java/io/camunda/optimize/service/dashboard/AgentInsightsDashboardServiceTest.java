/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.dashboard;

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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.dashboard.DashboardDefinitionRestDto;
import io.camunda.optimize.dto.optimize.query.dashboard.DashboardDefinitionUpdateDto;
import io.camunda.optimize.dto.optimize.query.dashboard.tile.DashboardReportTileDto;
import io.camunda.optimize.dto.optimize.query.report.single.ViewProperty;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationDto;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType;
import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessVisualization;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.NoneDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.CompletedInstancesOnlyFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.HasAgentInstancesFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ResolvedIncidentFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.AgentModelGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.FlowNodesGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.ProcessDefinitionVersionGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import io.camunda.optimize.service.db.reader.DashboardReader;
import io.camunda.optimize.service.db.writer.DashboardWriter;
import io.camunda.optimize.service.db.writer.ReportWriter;
import io.camunda.optimize.service.util.configuration.AgenticPhase2Configuration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.EntityConfiguration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AgentInsightsDashboardServiceTest {

  private final DashboardWriter dashboardWriter = mock(DashboardWriter.class);
  private final DashboardReader dashboardReader = mock(DashboardReader.class);
  private final ReportWriter reportWriter = mock(ReportWriter.class);
  private final ConfigurationService configurationService = mock(ConfigurationService.class);
  private final EntityConfiguration entityConfiguration = new EntityConfiguration();
  private final AgenticPhase2Configuration phase2Configuration = new AgenticPhase2Configuration();

  private final AgentInsightsDashboardService underTest =
      new AgentInsightsDashboardService(
          dashboardWriter, dashboardReader, reportWriter, configurationService);

  @BeforeEach
  void setUp() {
    entityConfiguration.setCreateOnStartup(true);
    when(configurationService.getEntityConfiguration()).thenReturn(entityConfiguration);
    when(configurationService.getAgenticPhase2Configuration()).thenReturn(phase2Configuration);
    when(dashboardReader.getDashboard(AGENT_INSIGHTS_DASHBOARD_ID)).thenReturn(Optional.empty());
  }

  @Test
  void shouldSeedOnStartupWhenPhase2IsEnabled() {
    // given
    phase2Configuration.setEnabled(true);

    // when
    underTest.init();

    // then
    verify(dashboardWriter).saveDashboard(any());
  }

  @Test
  void shouldNotSeedOnStartupWhenPhase2IsDisabled() {
    // given
    phase2Configuration.setEnabled(false);

    // when
    underTest.init();

    // then
    verifyNoInteractions(dashboardWriter, reportWriter);
  }

  @Test
  void shouldSaveDashboardWithOneTilePerReport() {
    // when
    underTest.reconcile();

    // then
    final ArgumentCaptor<DashboardDefinitionRestDto> captor =
        ArgumentCaptor.forClass(DashboardDefinitionRestDto.class);
    verify(dashboardWriter).saveDashboard(captor.capture());
    final DashboardDefinitionRestDto dashboard = captor.getValue();
    assertThat(dashboard.getId()).isEqualTo(AGENT_INSIGHTS_DASHBOARD_ID);
    assertThat(dashboard.isAgentInsightsDashboard()).isTrue();
    assertThat(dashboard.isSystemGeneratedDashboard()).isTrue();
    assertThat(dashboard.getCollectionId()).isNull();
    assertThat(dashboard.getTiles())
        .extracting(DashboardReportTileDto::getId, DashboardReportTileDto::getConfiguration)
        .containsExactly(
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
  void shouldPlaceTilesWithoutOverlap() {
    // when
    underTest.reconcile();

    // then
    final ArgumentCaptor<DashboardDefinitionRestDto> captor =
        ArgumentCaptor.forClass(DashboardDefinitionRestDto.class);
    verify(dashboardWriter).saveDashboard(captor.capture());
    final List<DashboardReportTileDto> tiles = captor.getValue().getTiles();
    for (int i = 0; i < tiles.size(); i++) {
      for (int j = i + 1; j < tiles.size(); j++) {
        assertThat(overlap(tiles.get(i), tiles.get(j)))
            .as("%s overlaps %s", tiles.get(i).getId(), tiles.get(j).getId())
            .isFalse();
      }
    }
  }

  @Test
  void shouldUpdateExistingDashboardInsteadOfSavingASecondOne() {
    // given
    when(dashboardReader.getDashboard(AGENT_INSIGHTS_DASHBOARD_ID))
        .thenReturn(Optional.of(new DashboardDefinitionRestDto()));

    // when
    underTest.reconcile();

    // then
    verify(dashboardWriter, never()).saveDashboard(any());
    verify(dashboardWriter)
        .updateDashboard(any(DashboardDefinitionUpdateDto.class), eq(AGENT_INSIGHTS_DASHBOARD_ID));
  }

  @Test
  void shouldSeedTotalTokensAsAgentRunReportOverCompletedRuns() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(TOTAL_TOKENS_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties())
        .containsExactly(
            ViewProperty.FREQUENCY,
            ViewProperty.TOTAL_TOKENS,
            ViewProperty.INPUT_TOKENS,
            ViewProperty.OUTPUT_TOKENS,
            ViewProperty.CACHE_READ_TOKENS,
            ViewProperty.CACHE_WRITE_TOKENS,
            ViewProperty.REASONING_TOKENS);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(
            new AggregationDto(AggregationType.SUM), new AggregationDto(AggregationType.AVERAGE));
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedProcessDurationAsP50AndP95OfCompletedAgenticInstances() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(PROCESS_DURATION_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.PROCESS_INSTANCE);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.DURATION);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(
            new AggregationDto(AggregationType.PERCENTILE, 50.0),
            new AggregationDto(AggregationType.PERCENTILE, 95.0));
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class, HasAgentInstancesFilterDto.class);
  }

  @Test
  void shouldSeedAgentRunDurationAsAverageP50AndP95OfCompletedRuns() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(AGENT_RUN_DURATION_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.DURATION);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(
            new AggregationDto(AggregationType.AVERAGE),
            new AggregationDto(AggregationType.PERCENTILE, 50.0),
            new AggregationDto(AggregationType.PERCENTILE, 95.0));
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedIncidentRateAsPercentageOfCompletedAgenticInstances() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(INCIDENT_RATE_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.PROCESS_INSTANCE);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.PERCENTAGE);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(
            CompletedInstancesOnlyFilterDto.class,
            HasAgentInstancesFilterDto.class,
            ResolvedIncidentFilterDto.class);
  }

  @Test
  void shouldSeedTokensPerAgentInstanceByVersionAsAverageTotalTokensOfCompletedRuns() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(VERSION_TOKENS_PER_RUN_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.TOTAL_TOKENS);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(new AggregationDto(AggregationType.AVERAGE));
    assertThat(data.getGroupBy()).isInstanceOf(ProcessDefinitionVersionGroupByDto.class);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedDurationP50ByVersionWithTheInstancesOfTheProcessDurationTile() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(VERSION_DURATION_P50_REPORT_ID);
    final ProcessReportDataDto processDuration = capturedReportData(PROCESS_DURATION_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getView()).isEqualTo(processDuration.getView());
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(new AggregationDto(AggregationType.PERCENTILE, 50.0));
    assertThat(data.getGroupBy()).isInstanceOf(ProcessDefinitionVersionGroupByDto.class);
    assertThat(data.getFilter()).isEqualTo(processDuration.getFilter());
  }

  @Test
  void shouldSeedIncidentRateByVersionWithTheDefinitionOfTheIncidentRateTile() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(VERSION_INCIDENT_RATE_REPORT_ID);
    final ProcessReportDataDto incidentRate = capturedReportData(INCIDENT_RATE_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getView()).isEqualTo(incidentRate.getView());
    assertThat(data.getGroupBy()).isInstanceOf(ProcessDefinitionVersionGroupByDto.class);
    assertThat(data.getFilter()).isEqualTo(incidentRate.getFilter());
  }

  @Test
  void shouldSeedTokensByModelOverTimeAsTotalTokensPerDaySplitByModel() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(TOKENS_BY_MODEL_OVER_TIME_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.TOTAL_TOKENS);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(new AggregationDto(AggregationType.SUM));
    assertThat(data.getGroupBy()).isInstanceOf(EndDateGroupByDto.class);
    assertThat(((DateGroupByValueDto) data.getGroupBy().getValue()).getUnit())
        .isEqualTo(AggregateByDateUnit.DAY);
    assertThat(data.getDistributedBy()).isInstanceOf(AgentModelDistributedByDto.class);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedTokensByTypeOverTimeAsOneTokenSumPerTypeAndDay() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(TOKENS_BY_TYPE_OVER_TIME_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties())
        .containsExactly(
            ViewProperty.INPUT_TOKENS,
            ViewProperty.OUTPUT_TOKENS,
            ViewProperty.CACHE_READ_TOKENS,
            ViewProperty.CACHE_WRITE_TOKENS);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(new AggregationDto(AggregationType.SUM));
    assertThat(data.getGroupBy()).isInstanceOf(EndDateGroupByDto.class);
    assertThat(((DateGroupByValueDto) data.getGroupBy().getValue()).getUnit())
        .isEqualTo(AggregateByDateUnit.DAY);
    assertThat(data.getDistributedBy()).isInstanceOf(NoneDistributedByDto.class);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedTopModelsAsTokenSumsGroupedByModel() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(TOP_MODELS_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties())
        .containsExactly(
            ViewProperty.INPUT_TOKENS,
            ViewProperty.OUTPUT_TOKENS,
            ViewProperty.TOTAL_TOKENS,
            ViewProperty.CACHE_READ_TOKENS,
            ViewProperty.CACHE_WRITE_TOKENS);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(new AggregationDto(AggregationType.SUM));
    assertThat(data.getGroupBy()).isInstanceOf(AgentModelGroupByDto.class);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedAgentInventoryAsRawAgentRunTableOverCompletedRuns() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(AGENT_INVENTORY_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.AGENT_RUN);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.RAW_DATA);
    assertThat(data.getVisualization()).isEqualTo(ProcessVisualization.TABLE);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class);
  }

  @Test
  void shouldSeedToolCallsHeatmapAsToolCallSumsPerElementOfCompletedAgenticInstances() {
    // when
    underTest.reconcile();

    // then
    final ProcessReportDataDto data = capturedReportData(TOOL_CALLS_HEATMAP_REPORT_ID);
    assertThat(data.isAgentInsightsReport()).isTrue();
    assertThat(data.getDefinitions()).isEmpty();
    assertThat(data.getView().getEntity()).isEqualTo(ProcessViewEntity.FLOW_NODE);
    assertThat(data.getView().getProperties()).containsExactly(ViewProperty.TOOL_CALLS);
    assertThat(data.getConfiguration().getAggregationTypes())
        .containsExactly(new AggregationDto(AggregationType.SUM));
    assertThat(data.getGroupBy()).isInstanceOf(FlowNodesGroupByDto.class);
    assertThat(data.getVisualization()).isEqualTo(ProcessVisualization.HEAT);
    assertThat(data.getFilter())
        .extracting(ProcessFilterDto::getClass)
        .containsExactly(CompletedInstancesOnlyFilterDto.class, HasAgentInstancesFilterDto.class);
  }

  private ProcessReportDataDto capturedReportData(final String reportId) {
    final ArgumentCaptor<ProcessReportDataDto> captor =
        ArgumentCaptor.forClass(ProcessReportDataDto.class);
    verify(reportWriter)
        .createOrUpdateSingleProcessReport(
            eq(reportId), isNull(), captor.capture(), any(), isNull(), isNull());
    return captor.getValue();
  }

  private static boolean overlap(
      final DashboardReportTileDto one, final DashboardReportTileDto other) {
    return one.getPosition().getX() < other.getPosition().getX() + other.getDimensions().getWidth()
        && other.getPosition().getX() < one.getPosition().getX() + one.getDimensions().getWidth()
        && one.getPosition().getY() < other.getPosition().getY() + other.getDimensions().getHeight()
        && other.getPosition().getY() < one.getPosition().getY() + one.getDimensions().getHeight();
  }
}
