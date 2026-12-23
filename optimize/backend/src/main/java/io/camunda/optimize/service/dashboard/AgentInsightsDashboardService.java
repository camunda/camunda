/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.dashboard;

import io.camunda.optimize.dto.optimize.query.dashboard.DashboardDefinitionRestDto;
import io.camunda.optimize.dto.optimize.query.dashboard.DashboardDefinitionUpdateDto;
import io.camunda.optimize.dto.optimize.query.dashboard.tile.DashboardReportTileDto;
import io.camunda.optimize.dto.optimize.query.dashboard.tile.DashboardTileType;
import io.camunda.optimize.dto.optimize.query.dashboard.tile.DimensionDto;
import io.camunda.optimize.dto.optimize.query.dashboard.tile.PositionDto;
import io.camunda.optimize.dto.optimize.query.report.single.ViewProperty;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationDto;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.AggregationType;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.SingleReportConfigurationDto;
import io.camunda.optimize.dto.optimize.query.report.single.group.AggregateByDateUnit;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessVisualization;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.NoneDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.ProcessReportDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.util.ProcessFilterBuilder;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.AgentModelGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.FlowNodesGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.NoneGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.ProcessDefinitionVersionGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.ProcessGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import io.camunda.optimize.service.db.reader.DashboardReader;
import io.camunda.optimize.service.db.writer.DashboardWriter;
import io.camunda.optimize.service.db.writer.ReportWriter;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Seeds the agent insights dashboard that the Hub agents page reads, following {@link
 * BusinessValueDashboardService}: fixed report ids, upserted on every startup. Hub finds a tile by
 * its {@code configuration.tile} value and evaluates the report with the date range in the body.
 *
 * <p>Seeded only while agentic Phase 2 is switched on.
 */
@Component
public class AgentInsightsDashboardService {

  public static final String AGENT_INSIGHTS_DASHBOARD_ID = "agent-insights-dashboard";
  public static final String AGENT_INSIGHTS_DASHBOARD_NAME = "Agent insights";

  public static final String TILE_CONFIG_SECTION = "section";
  public static final String TILE_CONFIG_TILE = "tile";
  public static final String SECTION_SUMMARY = "summary";
  public static final String TILE_TOTAL_TOKENS = "totalTokens";
  public static final String TILE_PROCESS_DURATION = "processDuration";
  public static final String TILE_INCIDENT_RATE = "incidentRate";
  public static final String TILE_AGENT_RUN_DURATION = "agentRunDuration";
  public static final String SECTION_MODELS = "models";
  public static final String TILE_TOKENS_BY_MODEL_OVER_TIME = "tokensByModelOverTime";
  public static final String TILE_TOP_MODELS = "topModels";
  public static final String SECTION_INVENTORY = "inventory";
  public static final String TILE_AGENT_INVENTORY = "agentInventory";
  public static final String SECTION_HEATMAP = "heatmap";
  public static final String TILE_TOOL_CALLS_HEATMAP = "toolCallsHeatmap";
  public static final String SECTION_COMPARE_VERSIONS = "compareVersions";
  public static final String TILE_VERSION_TOKENS_PER_RUN = "versionTokensPerRun";
  public static final String TILE_VERSION_DURATION_P50 = "versionDurationP50";
  public static final String TILE_VERSION_INCIDENT_RATE = "versionIncidentRate";
  public static final String SECTION_TOKENS = "tokens";
  public static final String TILE_TOKENS_BY_TYPE_OVER_TIME = "tokensByTypeOverTime";

  // Ids are UUIDv3 over these seed strings, so a seed is part of the persisted contract with Hub:
  // changing one orphans its report on every existing installation.
  public static final String TOTAL_TOKENS_REPORT_ID = idFromSeed("agent-insights-total-tokens");
  public static final String PROCESS_DURATION_REPORT_ID =
      idFromSeed("agent-insights-process-duration");
  public static final String INCIDENT_RATE_REPORT_ID = idFromSeed("agent-insights-incident-rate");
  public static final String AGENT_RUN_DURATION_REPORT_ID =
      idFromSeed("agent-insights-agent-run-duration");
  public static final String TOKENS_BY_MODEL_OVER_TIME_REPORT_ID =
      idFromSeed("agent-insights-tokens-by-model-over-time");
  public static final String TOP_MODELS_REPORT_ID = idFromSeed("agent-insights-top-models");
  public static final String AGENT_INVENTORY_REPORT_ID =
      idFromSeed("agent-insights-agent-inventory");
  public static final String TOOL_CALLS_HEATMAP_REPORT_ID =
      idFromSeed("agent-insights-tool-calls-heatmap");
  public static final String VERSION_TOKENS_PER_RUN_REPORT_ID =
      idFromSeed("agent-insights-version-tokens-per-run");
  public static final String VERSION_DURATION_P50_REPORT_ID =
      idFromSeed("agent-insights-version-duration-p50");
  public static final String VERSION_INCIDENT_RATE_REPORT_ID =
      idFromSeed("agent-insights-version-incident-rate");
  public static final String TOKENS_BY_TYPE_OVER_TIME_REPORT_ID =
      idFromSeed("agent-insights-tokens-by-type-over-time");

  // The summary tiles fill the first row side by side, and the inventory spans the row below them.
  private static final int SUMMARY_TILE_WIDTH = 6;
  private static final int SUMMARY_TILE_HEIGHT = 2;
  private static final int SUMMARY_TILE_COUNT = 3;
  private static final int MODELS_TILE_WIDTH = SUMMARY_TILE_COUNT * SUMMARY_TILE_WIDTH / 2;
  private static final int MODELS_TILE_HEIGHT = 4;
  private static final int INVENTORY_TILE_HEIGHT = 6;
  private static final int HEATMAP_TILE_HEIGHT = 4;
  private static final int TOKENS_TILE_HEIGHT = 4;

  private static final Logger LOG = LoggerFactory.getLogger(AgentInsightsDashboardService.class);

  private final DashboardWriter dashboardWriter;
  private final DashboardReader dashboardReader;
  private final ReportWriter reportWriter;
  private final ConfigurationService configurationService;

  public AgentInsightsDashboardService(
      final DashboardWriter dashboardWriter,
      final DashboardReader dashboardReader,
      final ReportWriter reportWriter,
      final ConfigurationService configurationService) {
    this.dashboardWriter = dashboardWriter;
    this.dashboardReader = dashboardReader;
    this.reportWriter = reportWriter;
    this.configurationService = configurationService;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void init() {
    if (configurationService.getEntityConfiguration().getCreateOnStartup()
        && configurationService.getAgenticPhase2Configuration().isEnabled()) {
      LOG.info("Reconciling agent insights dashboard");
      reconcile();
      LOG.info("Finished reconciling agent insights dashboard");
    }
  }

  public void reconcile() {
    final List<DashboardReportTileDto> tiles = new ArrayList<>();
    tiles.add(buildTotalTokensTile());
    tiles.add(buildProcessDurationTile());
    tiles.add(buildIncidentRateTile());
    tiles.add(buildTokensByModelOverTimeTile());
    tiles.add(buildTopModelsTile());
    tiles.add(buildAgentInventoryTile());
    tiles.add(buildAgentRunDurationTile());
    tiles.add(buildToolCallsHeatmapTile());
    tiles.add(buildVersionTokensPerRunTile());
    tiles.add(buildVersionDurationP50Tile());
    tiles.add(buildVersionIncidentRateTile());
    tiles.add(buildTokensByTypeOverTimeTile());

    final DashboardDefinitionRestDto dashboard = buildDashboard(tiles);
    if (dashboardReader.getDashboard(AGENT_INSIGHTS_DASHBOARD_ID).isEmpty()) {
      dashboardWriter.saveDashboard(dashboard);
    } else {
      dashboardWriter.updateDashboard(toUpdateDto(dashboard), AGENT_INSIGHTS_DASHBOARD_ID);
    }
  }

  // Run count, total tokens (sum and average per run) and the token breakdown of completed agent
  // runs. Every property gets both aggregations, so the breakdown also returns averages; Hub picks
  // measures by property and aggregation and ignores the ones it does not show.
  private DashboardReportTileDto buildTotalTokensTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(
                ProcessViewEntity.AGENT_RUN,
                List.of(
                    ViewProperty.FREQUENCY,
                    ViewProperty.TOTAL_TOKENS,
                    ViewProperty.INPUT_TOKENS,
                    ViewProperty.OUTPUT_TOKENS,
                    ViewProperty.CACHE_READ_TOKENS,
                    ViewProperty.CACHE_WRITE_TOKENS,
                    ViewProperty.REASONING_TOKENS)),
            List.of(
                new AggregationDto(AggregationType.SUM),
                new AggregationDto(AggregationType.AVERAGE)),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            ProcessVisualization.NUMBER);
    reportWriter.createOrUpdateSingleProcessReport(
        TOTAL_TOKENS_REPORT_ID, null, reportData, "Total tokens", null, null);
    return buildSummaryTile(TOTAL_TOKENS_REPORT_ID, 0, TILE_TOTAL_TOKENS);
  }

  private DashboardReportTileDto buildProcessDurationTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.PROCESS_INSTANCE, ViewProperty.DURATION),
            List.of(
                new AggregationDto(AggregationType.PERCENTILE, 50.0),
                new AggregationDto(AggregationType.PERCENTILE, 95.0)),
            completedAgenticInstances().buildList(),
            ProcessVisualization.NUMBER);
    reportWriter.createOrUpdateSingleProcessReport(
        PROCESS_DURATION_REPORT_ID, null, reportData, "Process duration", null, null);
    return buildSummaryTile(PROCESS_DURATION_REPORT_ID, 1, TILE_PROCESS_DURATION);
  }

  // Share of completed agentic process instances with a resolved incident, as the Phase 1
  // incident rate. The agentic baseline keeps non-agentic instances out of the denominator.
  private DashboardReportTileDto buildIncidentRateTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.PROCESS_INSTANCE, ViewProperty.PERCENTAGE),
            List.of(),
            completedAgenticInstances().withResolvedIncident().add().buildList(),
            ProcessVisualization.NUMBER);
    reportWriter.createOrUpdateSingleProcessReport(
        INCIDENT_RATE_REPORT_ID, null, reportData, "Incident rate", null, null);
    return buildSummaryTile(INCIDENT_RATE_REPORT_ID, 2, TILE_INCIDENT_RATE);
  }

  // Total tokens of completed agent runs per day, split by model. Hub sends the date unit (day or
  // week) with every evaluation; day is only the default.
  private DashboardReportTileDto buildTokensByModelOverTimeTile() {
    final var groupBy = new EndDateGroupByDto();
    groupBy.setValue(new DateGroupByValueDto(AggregateByDateUnit.DAY));
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.AGENT_RUN, ViewProperty.TOTAL_TOKENS),
            List.of(new AggregationDto(AggregationType.SUM)),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            groupBy,
            new AgentModelDistributedByDto(),
            ProcessVisualization.BAR);
    reportWriter.createOrUpdateSingleProcessReport(
        TOKENS_BY_MODEL_OVER_TIME_REPORT_ID,
        null,
        reportData,
        "Total tokens by model over time",
        null,
        null);
    return buildTile(
        TOKENS_BY_MODEL_OVER_TIME_REPORT_ID,
        new PositionDto(0, SUMMARY_TILE_HEIGHT),
        new DimensionDto(MODELS_TILE_WIDTH, MODELS_TILE_HEIGHT),
        SECTION_MODELS,
        TILE_TOKENS_BY_MODEL_OVER_TIME);
  }

  // Input, output, total, cache read and cache write tokens of completed agent runs per model.
  // Every measure has the same model keys, sorted by key; Hub joins them and picks the top N.
  private DashboardReportTileDto buildTopModelsTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(
                ProcessViewEntity.AGENT_RUN,
                List.of(
                    ViewProperty.INPUT_TOKENS,
                    ViewProperty.OUTPUT_TOKENS,
                    ViewProperty.TOTAL_TOKENS,
                    ViewProperty.CACHE_READ_TOKENS,
                    ViewProperty.CACHE_WRITE_TOKENS)),
            List.of(new AggregationDto(AggregationType.SUM)),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            new AgentModelGroupByDto(),
            new NoneDistributedByDto(),
            ProcessVisualization.TABLE);
    reportWriter.createOrUpdateSingleProcessReport(
        TOP_MODELS_REPORT_ID, null, reportData, "Top models by tokens", null, null);
    return buildTile(
        TOP_MODELS_REPORT_ID,
        new PositionDto(MODELS_TILE_WIDTH, SUMMARY_TILE_HEIGHT),
        new DimensionDto(MODELS_TILE_WIDTH, MODELS_TILE_HEIGHT),
        SECTION_MODELS,
        TILE_TOP_MODELS);
  }

  // One row per agent with a completed run in the range, sorted by agent instances; Hub asks for
  // every row and searches and sorts client-side.
  private DashboardReportTileDto buildAgentInventoryTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.AGENT_RUN, ViewProperty.RAW_DATA),
            List.of(),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            ProcessVisualization.TABLE);
    reportWriter.createOrUpdateSingleProcessReport(
        AGENT_INVENTORY_REPORT_ID, null, reportData, "Agent inventory", null, null);
    return buildTile(
        AGENT_INVENTORY_REPORT_ID,
        new PositionDto(0, SUMMARY_TILE_HEIGHT + MODELS_TILE_HEIGHT),
        new DimensionDto(SUMMARY_TILE_COUNT * SUMMARY_TILE_WIDTH, INVENTORY_TILE_HEIGHT),
        SECTION_INVENTORY,
        TILE_AGENT_INVENTORY);
  }

  // Average, P50 and P95 of the duration of completed agent runs: per run, so each run of a
  // multi-instance agent counts on its own. Hub finds tiles by their configuration, not by their
  // position, so the tile goes below the inventory and leaves the other tiles where they are.
  private DashboardReportTileDto buildAgentRunDurationTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.AGENT_RUN, ViewProperty.DURATION),
            List.of(
                new AggregationDto(AggregationType.AVERAGE),
                new AggregationDto(AggregationType.PERCENTILE, 50.0),
                new AggregationDto(AggregationType.PERCENTILE, 95.0)),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            ProcessVisualization.NUMBER);
    reportWriter.createOrUpdateSingleProcessReport(
        AGENT_RUN_DURATION_REPORT_ID, null, reportData, "Agent run duration", null, null);
    return buildTile(
        AGENT_RUN_DURATION_REPORT_ID,
        new PositionDto(0, SUMMARY_TILE_HEIGHT + MODELS_TILE_HEIGHT + INVENTORY_TILE_HEIGHT),
        new DimensionDto(SUMMARY_TILE_WIDTH, SUMMARY_TILE_HEIGHT),
        SECTION_SUMMARY,
        TILE_AGENT_RUN_DURATION);
  }

  // Tool calls of completed agentic process instances summed per agent element, from the nested
  // agentInstances list, like the Phase 1 heatmap. Hub shows it only once one process is selected,
  // because the heatmap needs that process's BPMN XML.
  private DashboardReportTileDto buildToolCallsHeatmapTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.FLOW_NODE, ViewProperty.TOOL_CALLS),
            List.of(new AggregationDto(AggregationType.SUM)),
            completedAgenticInstances().buildList(),
            new FlowNodesGroupByDto(),
            new NoneDistributedByDto(),
            ProcessVisualization.HEAT);
    reportWriter.createOrUpdateSingleProcessReport(
        TOOL_CALLS_HEATMAP_REPORT_ID, null, reportData, "Tool calls heatmap", null, null);
    return buildTile(
        TOOL_CALLS_HEATMAP_REPORT_ID,
        new PositionDto(
            0,
            SUMMARY_TILE_HEIGHT + MODELS_TILE_HEIGHT + INVENTORY_TILE_HEIGHT + SUMMARY_TILE_HEIGHT),
        new DimensionDto(SUMMARY_TILE_COUNT * SUMMARY_TILE_WIDTH, HEATMAP_TILE_HEIGHT),
        SECTION_HEATMAP,
        TILE_TOOL_CALLS_HEATMAP);
  }

  // The Compare versions table on the single process page: one column per tile, each grouped by
  // process version. Hub joins the three results on the version key and sorts the rows. Grouping by
  // version only makes sense for one process, so Hub evaluates these tiles with a process selected.
  private DashboardReportTileDto buildVersionTokensPerRunTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.AGENT_RUN, ViewProperty.TOTAL_TOKENS),
            List.of(new AggregationDto(AggregationType.AVERAGE)),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            new ProcessDefinitionVersionGroupByDto(),
            new NoneDistributedByDto(),
            ProcessVisualization.TABLE);
    reportWriter.createOrUpdateSingleProcessReport(
        VERSION_TOKENS_PER_RUN_REPORT_ID,
        null,
        reportData,
        "Tokens per agent instance by version",
        null,
        null);
    return buildCompareVersionsTile(
        VERSION_TOKENS_PER_RUN_REPORT_ID, 0, TILE_VERSION_TOKENS_PER_RUN);
  }

  // Same instances and duration as the process duration tile, per version.
  private DashboardReportTileDto buildVersionDurationP50Tile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.PROCESS_INSTANCE, ViewProperty.DURATION),
            List.of(new AggregationDto(AggregationType.PERCENTILE, 50.0)),
            completedAgenticInstances().buildList(),
            new ProcessDefinitionVersionGroupByDto(),
            new NoneDistributedByDto(),
            ProcessVisualization.TABLE);
    reportWriter.createOrUpdateSingleProcessReport(
        VERSION_DURATION_P50_REPORT_ID,
        null,
        reportData,
        "Process duration P50 by version",
        null,
        null);
    return buildCompareVersionsTile(VERSION_DURATION_P50_REPORT_ID, 1, TILE_VERSION_DURATION_P50);
  }

  // Same definition as the incident rate tile, per version: the denominator is counted per
  // version too, so each row is the share of that version's completed agentic instances.
  private DashboardReportTileDto buildVersionIncidentRateTile() {
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(ProcessViewEntity.PROCESS_INSTANCE, ViewProperty.PERCENTAGE),
            List.of(),
            completedAgenticInstances().withResolvedIncident().add().buildList(),
            new ProcessDefinitionVersionGroupByDto(),
            new NoneDistributedByDto(),
            ProcessVisualization.TABLE);
    reportWriter.createOrUpdateSingleProcessReport(
        VERSION_INCIDENT_RATE_REPORT_ID, null, reportData, "Incident rate by version", null, null);
    return buildCompareVersionsTile(VERSION_INCIDENT_RATE_REPORT_ID, 2, TILE_VERSION_INCIDENT_RATE);
  }

  // Input, output, cache read and cache write tokens of completed agent runs per day, one measure
  // each. Every measure has the same date keys, so Hub draws one line per measure without joining.
  // Hub sends the date unit (day or week) with every evaluation; day is only the default. The tile
  // goes below the Compare versions tiles, so no existing tile moves.
  private DashboardReportTileDto buildTokensByTypeOverTimeTile() {
    final EndDateGroupByDto groupBy = new EndDateGroupByDto();
    groupBy.setValue(new DateGroupByValueDto(AggregateByDateUnit.DAY));
    final ProcessReportDataDto reportData =
        reportData(
            new ProcessViewDto(
                ProcessViewEntity.AGENT_RUN,
                List.of(
                    ViewProperty.INPUT_TOKENS,
                    ViewProperty.OUTPUT_TOKENS,
                    ViewProperty.CACHE_READ_TOKENS,
                    ViewProperty.CACHE_WRITE_TOKENS)),
            List.of(new AggregationDto(AggregationType.SUM)),
            ProcessFilterBuilder.filter().completedInstancesOnly().add().buildList(),
            groupBy,
            new NoneDistributedByDto(),
            ProcessVisualization.LINE);
    reportWriter.createOrUpdateSingleProcessReport(
        TOKENS_BY_TYPE_OVER_TIME_REPORT_ID, null, reportData, "Token usage over time", null, null);
    return buildTile(
        TOKENS_BY_TYPE_OVER_TIME_REPORT_ID,
        new PositionDto(
            0,
            3 * SUMMARY_TILE_HEIGHT
                + MODELS_TILE_HEIGHT
                + INVENTORY_TILE_HEIGHT
                + HEATMAP_TILE_HEIGHT),
        new DimensionDto(SUMMARY_TILE_COUNT * SUMMARY_TILE_WIDTH, TOKENS_TILE_HEIGHT),
        SECTION_TOKENS,
        TILE_TOKENS_BY_TYPE_OVER_TIME);
  }

  private static ProcessFilterBuilder completedAgenticInstances() {
    return ProcessFilterBuilder.filter().completedInstancesOnly().add().hasAgentInstances().add();
  }

  private static ProcessReportDataDto reportData(
      final ProcessViewDto view,
      final List<AggregationDto> aggregations,
      final List<ProcessFilterDto<?>> filters,
      final ProcessVisualization visualization) {
    return reportData(
        view,
        aggregations,
        filters,
        new NoneGroupByDto(),
        new NoneDistributedByDto(),
        visualization);
  }

  private static ProcessReportDataDto reportData(
      final ProcessViewDto view,
      final List<AggregationDto> aggregations,
      final List<ProcessFilterDto<?>> filters,
      final ProcessGroupByDto<?> groupBy,
      final ProcessReportDistributedByDto<?> distributedBy,
      final ProcessVisualization visualization) {
    final var configuration = new SingleReportConfigurationDto();
    if (!aggregations.isEmpty()) {
      configuration.setAggregationTypes(aggregations.toArray(AggregationDto[]::new));
    }
    return ProcessReportDataDto.builder()
        .definitions(Collections.emptyList())
        .view(view)
        .groupBy(groupBy)
        .distributedBy(distributedBy)
        .visualization(visualization)
        .configuration(configuration)
        .filter(filters)
        .agentInsightsReport(true)
        .build();
  }

  private static DashboardReportTileDto buildSummaryTile(
      final String reportId, final int column, final String tile) {
    return buildTile(
        reportId,
        new PositionDto(column * SUMMARY_TILE_WIDTH, 0),
        new DimensionDto(SUMMARY_TILE_WIDTH, SUMMARY_TILE_HEIGHT),
        SECTION_SUMMARY,
        tile);
  }

  // Below the tool calls heatmap, so no existing tile moves.
  private static DashboardReportTileDto buildCompareVersionsTile(
      final String reportId, final int column, final String tile) {
    return buildTile(
        reportId,
        new PositionDto(
            column * SUMMARY_TILE_WIDTH,
            2 * SUMMARY_TILE_HEIGHT
                + MODELS_TILE_HEIGHT
                + INVENTORY_TILE_HEIGHT
                + HEATMAP_TILE_HEIGHT),
        new DimensionDto(SUMMARY_TILE_WIDTH, SUMMARY_TILE_HEIGHT),
        SECTION_COMPARE_VERSIONS,
        tile);
  }

  private static DashboardReportTileDto buildTile(
      final String reportId,
      final PositionDto position,
      final DimensionDto dimensions,
      final String section,
      final String tile) {
    return DashboardReportTileDto.builder()
        .id(reportId)
        .type(DashboardTileType.OPTIMIZE_REPORT)
        .position(position)
        .dimensions(dimensions)
        .configuration(Map.of(TILE_CONFIG_SECTION, section, TILE_CONFIG_TILE, tile))
        .build();
  }

  private static DashboardDefinitionRestDto buildDashboard(
      final List<DashboardReportTileDto> tiles) {
    final var dashboard = new DashboardDefinitionRestDto();
    dashboard.setId(AGENT_INSIGHTS_DASHBOARD_ID);
    dashboard.setName(AGENT_INSIGHTS_DASHBOARD_NAME);
    dashboard.setAgentInsightsDashboard(true);
    dashboard.setCollectionId(null);
    dashboard.setTiles(new ArrayList<>(tiles));
    return dashboard;
  }

  private static DashboardDefinitionUpdateDto toUpdateDto(final DashboardDefinitionRestDto source) {
    final var updateDto = new DashboardDefinitionUpdateDto();
    updateDto.setName(source.getName());
    updateDto.setTiles(source.getTiles());
    return updateDto;
  }

  private static String idFromSeed(final String seed) {
    return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
  }
}
