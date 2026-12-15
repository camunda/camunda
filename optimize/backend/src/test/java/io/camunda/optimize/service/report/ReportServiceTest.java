/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.IdResponseDto;
import io.camunda.optimize.dto.optimize.query.report.combined.CombinedReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.AgentModelGroupByDto;
import io.camunda.optimize.dto.optimize.rest.AuthorizationType;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.db.writer.ReportWriter;
import io.camunda.optimize.service.identity.AbstractIdentityService;
import io.camunda.optimize.service.relations.ReportRelationService;
import io.camunda.optimize.service.security.AuthorizedCollectionService;
import io.camunda.optimize.service.security.ReportAuthorizationService;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.EntityConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReportServiceTest {

  private static final String BPMN_PROCESS_ID = "invoice-process";
  private static final String OTHER_BPMN_PROCESS_ID = "shipping-process";

  private ReportReader reportReader;
  private ReportWriter reportWriter;
  private ReportService reportService;
  private ConfigurationService configurationService;
  private AbstractIdentityService identityService;
  private ReportAuthorizationService reportAuthorizationService;

  @BeforeEach
  void init() {
    reportReader = mock(ReportReader.class);
    reportWriter = mock(ReportWriter.class);
    configurationService = mock(ConfigurationService.class);
    identityService = mock(AbstractIdentityService.class);
    reportAuthorizationService = mock(ReportAuthorizationService.class);
    reportService =
        new ReportService(
            reportWriter,
            reportReader,
            reportAuthorizationService,
            mock(ReportRelationService.class),
            mock(AuthorizedCollectionService.class),
            identityService,
            mock(DefinitionService.class),
            configurationService);
  }

  @Test
  void shouldClearXmlForSingleDefinitionReport() {
    // given
    final SingleProcessReportDefinitionRequestDto report =
        singleProcessReport("report-1", BPMN_PROCESS_ID);
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(report));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, null);

    // then
    verify(reportWriter)
        .clearReportDefinitionXmlForReportIds(List.of("report-1"), BPMN_PROCESS_ID, null);
  }

  @Test
  void shouldClearXmlForComparisonReportWhereKeyIsFirstListedDefinition() {
    // given -- a comparison report referencing BPMN_PROCESS_ID as its first of two definitions
    final ProcessReportDataDto comparisonData = new ProcessReportDataDto();
    comparisonData.setProcessDefinitionKey(BPMN_PROCESS_ID);
    comparisonData.getDefinitions().add(new ReportDataDefinitionDto(OTHER_BPMN_PROCESS_ID));
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(comparisonData);
    report.setId("report-3");
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(report));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, null);

    // then
    verify(reportWriter)
        .clearReportDefinitionXmlForReportIds(List.of("report-3"), BPMN_PROCESS_ID, null);
  }

  @Test
  void shouldNotClearXmlForReportWhereKeyIsNotFirstListedDefinition() {
    // given -- a comparison report referencing BPMN_PROCESS_ID only as its second definition
    final ProcessReportDataDto comparisonData = new ProcessReportDataDto();
    comparisonData.setProcessDefinitionKey(OTHER_BPMN_PROCESS_ID);
    comparisonData.getDefinitions().add(new ReportDataDefinitionDto(BPMN_PROCESS_ID));
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(comparisonData);
    report.setId("report-2");
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(report));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, null);

    // then
    verify(reportWriter, never()).clearReportDefinitionXmlForReportIds(anyList(), any(), any());
  }

  @Test
  void shouldIgnoreCombinedReportsAndNotClearXml() {
    // given
    final CombinedReportDefinitionRequestDto combinedReport =
        new CombinedReportDefinitionRequestDto();
    combinedReport.setId("combined-1");
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(combinedReport));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, null);

    // then
    verify(reportWriter, never()).clearReportDefinitionXmlForReportIds(anyList(), any(), any());
  }

  @Test
  void shouldNotClearXmlWhenReportIsScopedToADifferentTenant() {
    // given -- the report only covers tenant B; tenant A's data is what was deleted
    final SingleProcessReportDefinitionRequestDto report =
        singleProcessReport("report-4", BPMN_PROCESS_ID);
    report.getData().setTenantIds(new ArrayList<>(List.of("tenant-b")));
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(report));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, "tenant-a");

    // then
    verify(reportWriter, never()).clearReportDefinitionXmlForReportIds(anyList(), any(), any());
  }

  @Test
  void shouldClearXmlWhenReportIncludesTheAffectedTenantAmongMultiple() {
    // given -- the report spans both tenants, one of which was just deleted
    final SingleProcessReportDefinitionRequestDto report =
        singleProcessReport("report-5", BPMN_PROCESS_ID);
    report.getData().setTenantIds(new ArrayList<>(List.of("tenant-a", "tenant-b")));
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(report));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, "tenant-a");

    // then
    verify(reportWriter)
        .clearReportDefinitionXmlForReportIds(List.of("report-5"), BPMN_PROCESS_ID, "tenant-a");
  }

  @Test
  void shouldClearXmlWhenReportsTenantIdsIsNull() {
    // given -- a report has a null tenantIds list on its first definition
    final SingleProcessReportDefinitionRequestDto report =
        singleProcessReport("report-6", BPMN_PROCESS_ID);
    report.getData().setTenantIds(null);
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of(report));

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, "tenant-a");

    // then
    verify(reportWriter)
        .clearReportDefinitionXmlForReportIds(List.of("report-6"), BPMN_PROCESS_ID, "tenant-a");
  }

  @Test
  void shouldNotCallWriterWhenNoCandidatesFound() {
    // given
    when(reportReader.getAllReportsForProcessDefinitionKeyOmitXml(BPMN_PROCESS_ID))
        .thenReturn(List.of());

    // when
    reportService.clearCachedReportXml(BPMN_PROCESS_ID, null);

    // then
    verify(reportWriter, never()).clearReportDefinitionXmlForReportIds(anyList(), any(), any());
  }

  @Test
  void shouldRejectCreatingReportThatUsesAgentRunOnlyParts() {
    // given
    stubEntityNameLimit();
    final ProcessReportDataDto data = new ProcessReportDataDto();
    data.setGroupBy(new AgentModelGroupByDto());
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(data);

    // when / then
    assertThatThrownBy(() -> reportService.createNewSingleProcessReport("user", report))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("the agentModel group-by");
    verify(reportWriter, never()).createNewSingleProcessReport(any(), any(), any(), any(), any());
  }

  @Test
  void shouldCreateReportWithoutAgentRunOnlyParts() {
    // given
    stubEntityNameLimit();
    when(identityService.getEnabledAuthorizations())
        .thenReturn(List.of(AuthorizationType.ENTITY_EDITOR));
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(new ProcessReportDataDto());

    // when
    reportService.createNewSingleProcessReport("user", report);

    // then
    verify(reportWriter).createNewSingleProcessReport(any(), any(), any(), any(), any());
  }

  private void stubEntityNameLimit() {
    when(configurationService.getEntityConfiguration()).thenReturn(new EntityConfiguration());
  }

  @Test
  void shouldListOnlyTheReportsTheApiClientIsAuthorizedTo() {
    // given
    final var visible = singleProcessReport("visible", BPMN_PROCESS_ID);
    final var hidden = singleProcessReport("hidden", OTHER_BPMN_PROCESS_ID);
    when(reportReader.getReportsForCollectionOmitXml("collection-1"))
        .thenReturn(List.of(visible, hidden));
    when(reportAuthorizationService.isApiClientAuthorizedToAccessReportDefinition(visible))
        .thenReturn(true);
    when(reportAuthorizationService.isApiClientAuthorizedToAccessReportDefinition(hidden))
        .thenReturn(false);

    // when
    final var ids = reportService.getAllReportIdsInCollection("collection-1");

    // then
    assertThat(ids).extracting(IdResponseDto::getId).containsExactly("visible");
  }

  @Test
  void shouldNotDeleteAReportWhoseTenantsTheApiClientDoesNotHave() {
    // given
    final var report = singleProcessReport("report-1", BPMN_PROCESS_ID);
    when(reportReader.getReport("report-1")).thenReturn(Optional.of(report));
    doThrow(new ForbiddenException("denied"))
        .when(reportAuthorizationService)
        .validateApiClientAuthorizedToReportsOrFail(List.of(report));

    // when / then
    assertThatThrownBy(() -> reportService.deleteReport("report-1"))
        .isInstanceOf(ForbiddenException.class);
    verify(reportWriter, never()).deleteSingleReport(any());
  }

  private SingleProcessReportDefinitionRequestDto singleProcessReport(
      final String reportId, final String definitionKey) {
    final ProcessReportDataDto data = new ProcessReportDataDto();
    data.setProcessDefinitionKey(definitionKey);
    final SingleProcessReportDefinitionRequestDto report =
        new SingleProcessReportDefinitionRequestDto(data);
    report.setId(reportId);
    return report;
  }
}
