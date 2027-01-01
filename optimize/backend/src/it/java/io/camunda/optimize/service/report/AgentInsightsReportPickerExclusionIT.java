/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.report;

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

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.query.report.ReportDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.service.dashboard.AgentInsightsDashboardService;
import io.camunda.optimize.service.db.reader.ReportReader;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The agent insights reports only serve Hub. Like the agentic control reports ({@link
 * AgenticControlReportPickerExclusionIT}), they must not be offered in the dashboard "Add a Report"
 * picker, which is backed by {@link ReportReader#getAllPrivateReportsOmitXml()}. Runs against
 * whichever database the IT suite is configured with, covering Elasticsearch and OpenSearch.
 */
class AgentInsightsReportPickerExclusionIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final List<String> AGENT_INSIGHTS_REPORT_IDS =
      List.of(
          TOTAL_TOKENS_REPORT_ID,
          PROCESS_DURATION_REPORT_ID,
          INCIDENT_RATE_REPORT_ID,
          TOKENS_BY_MODEL_OVER_TIME_REPORT_ID,
          TOP_MODELS_REPORT_ID,
          AGENT_INVENTORY_REPORT_ID,
          AGENT_RUN_DURATION_REPORT_ID,
          TOOL_CALLS_HEATMAP_REPORT_ID,
          VERSION_TOKENS_PER_RUN_REPORT_ID,
          VERSION_DURATION_P50_REPORT_ID,
          VERSION_INCIDENT_RATE_REPORT_ID,
          TOKENS_BY_TYPE_OVER_TIME_REPORT_ID);

  private ReportReader reportReader;

  @BeforeEach
  void setUp() {
    embeddedOptimizeExtension.getBean(AgentInsightsDashboardService.class).reconcile();
    reportReader = embeddedOptimizeExtension.getBean(ReportReader.class);
  }

  @Test
  void shouldNotReturnAgentInsightsReportsInPrivateReportPicker() {
    // given
    assertThat(AGENT_INSIGHTS_REPORT_IDS)
        .allSatisfy(reportId -> assertThat(reportReader.getReport(reportId)).isPresent());

    // when
    final List<ReportDefinitionDto> reports = reportReader.getAllPrivateReportsOmitXml();

    // then
    assertThat(reports)
        .extracting(ReportDefinitionDto::getId)
        .doesNotContainAnyElementsOf(AGENT_INSIGHTS_REPORT_IDS);
    assertThat(reports)
        .noneMatch(
            report ->
                report.getData() instanceof final ProcessReportDataDto data
                    && data.isAgentInsightsReport());
  }
}
