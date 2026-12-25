/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.report;

import static io.camunda.optimize.dto.optimize.query.report.single.ViewProperty.FREQUENCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.query.report.ReportDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.DistributedByType;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.distributed.AgentModelDistributedByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.AgentModelGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.NoneGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.ProcessGroupByType;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import io.camunda.optimize.dto.optimize.rest.export.OptimizeEntityExportDto;
import io.camunda.optimize.dto.optimize.rest.export.report.SingleProcessReportDefinitionExportDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.db.writer.ReportWriter;
import io.camunda.optimize.service.entities.EntityImportService;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Agent run views, model group-bys and model splits only serve the seeded agent insights reports
 * that Hub evaluates. A user must not be able to save a report of their own that uses them, whether
 * by creating it, updating an existing report into one, or importing it from JSON. Runs against
 * whichever database the IT suite is configured with, covering Elasticsearch and OpenSearch.
 */
class AgentRunReportSaveRejectionIT extends AbstractBrokerlessZeebeCCSMIT {

  private static final String USER_ID = "testUser";

  private ReportService reportService;
  private ReportReader reportReader;

  @BeforeEach
  void setUp() {
    reportService = embeddedOptimizeExtension.getBean(ReportService.class);
    reportReader = embeddedOptimizeExtension.getBean(ReportReader.class);
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("agentRunReportShapes")
  void shouldRejectCreatingReport(
      final Supplier<ProcessReportDataDto> agentRunData, final String expectedPart) {
    // given
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(agentRunData.get());
    report.setName(uniqueName());

    // when / then
    assertThatThrownBy(() -> reportService.createNewSingleProcessReport(USER_ID, report))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining(expectedPart);
    assertNoReportNamed(report.getName());
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("agentRunReportShapes")
  void shouldRejectUpdatingReportIntoAgentRunReport(
      final Supplier<ProcessReportDataDto> agentRunData, final String expectedPart) {
    // given
    final String reportId = "user-report-" + UUID.randomUUID();
    embeddedOptimizeExtension
        .getBean(ReportWriter.class)
        .createOrUpdateSingleProcessReport(
            reportId, USER_ID, processInstanceReportData(), uniqueName(), null, null);
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
    final SingleProcessReportDefinitionRequestDto update =
        new SingleProcessReportDefinitionRequestDto(agentRunData.get());
    update.setName(uniqueName());

    // when / then
    assertThatThrownBy(
            () -> reportService.updateSingleProcessReport(reportId, update, USER_ID, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining(expectedPart);
    final ProcessReportDataDto stored =
        (ProcessReportDataDto) reportReader.getReport(reportId).orElseThrow().getData();
    assertThat(stored.getView().getEntity()).isEqualTo(ProcessViewEntity.PROCESS_INSTANCE);
    assertThat(stored.getGroupBy().getType()).isEqualTo(ProcessGroupByType.NONE);
    assertThat(stored.getDistributedBy().getType()).isEqualTo(DistributedByType.NONE);
  }

  @ParameterizedTest(name = "{1}")
  @MethodSource("agentRunReportShapes")
  void shouldRejectImportingReport(
      final Supplier<ProcessReportDataDto> agentRunData, final String expectedPart) {
    // given
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(agentRunData.get());
    report.setId("exported-report-" + UUID.randomUUID());
    report.setName(uniqueName());
    final Set<OptimizeEntityExportDto> export =
        Set.of(new SingleProcessReportDefinitionExportDto(report));

    // when / then
    assertThatThrownBy(
            () ->
                embeddedOptimizeExtension
                    .getBean(EntityImportService.class)
                    .importEntitiesAsUser(USER_ID, null, export))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining(report.getId())
        .hasMessageContaining(expectedPart);
    assertNoReportNamed(report.getName());
  }

  private static Stream<Arguments> agentRunReportShapes() {
    return Stream.of(
        Arguments.of(
            (Supplier<ProcessReportDataDto>)
                () -> {
                  final ProcessReportDataDto data = processInstanceReportData();
                  data.setView(new ProcessViewDto(ProcessViewEntity.AGENT_RUN, FREQUENCY));
                  return data;
                },
            "the agentRun view"),
        Arguments.of(
            (Supplier<ProcessReportDataDto>)
                () -> {
                  final ProcessReportDataDto data = processInstanceReportData();
                  data.setGroupBy(new AgentModelGroupByDto());
                  return data;
                },
            "the agentModel group-by"),
        Arguments.of(
            (Supplier<ProcessReportDataDto>)
                () -> {
                  final ProcessReportDataDto data = processInstanceReportData();
                  data.setDistributedBy(new AgentModelDistributedByDto());
                  return data;
                },
            "the agentModel split"));
  }

  private static ProcessReportDataDto processInstanceReportData() {
    return ProcessReportDataDto.builder()
        .definitions(new ArrayList<>())
        .view(new ProcessViewDto(ProcessViewEntity.PROCESS_INSTANCE, FREQUENCY))
        .groupBy(new NoneGroupByDto())
        .filter(new ArrayList<>())
        .build();
  }

  private void assertNoReportNamed(final String name) {
    databaseIntegrationTestExtension.refreshAllOptimizeIndices();
    final List<ReportDefinitionDto> reports = reportReader.getAllPrivateReportsOmitXml();
    assertThat(reports).extracting(ReportDefinitionDto::getName).doesNotContain(name);
  }

  private static String uniqueName() {
    return "Agent runs " + UUID.randomUUID();
  }
}
