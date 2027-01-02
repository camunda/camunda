/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.entities.report;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.rest.export.report.SingleProcessReportDefinitionExportDto;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.optimize.service.db.reader.AgentDefinitionReader;
import io.camunda.optimize.service.db.reader.DefinitionReader;
import io.camunda.optimize.service.db.schema.OptimizeIndexNameService;
import io.camunda.optimize.service.db.schema.index.report.SingleProcessReportIndex;
import io.camunda.optimize.service.db.writer.ReportWriter;
import io.camunda.optimize.service.exceptions.OptimizeImportDefinitionDoesNotExistException;
import io.camunda.optimize.service.report.ReportService;
import io.camunda.optimize.service.security.util.definition.DataSourceDefinitionAuthorizationService;
import io.camunda.optimize.service.tenant.TenantService;
import io.camunda.optimize.service.util.configuration.CacheConfiguration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.GlobalCacheConfiguration;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ReportImportServiceTest {

  @Mock private ReportService reportService;
  @Mock private ReportWriter reportWriter;
  @Mock private DefinitionReader definitionReader;
  @Mock private DataSourceDefinitionAuthorizationService definitionAuthorizationService;
  @Mock private TenantService tenantService;
  @Mock private AgentDefinitionReader agentDefinitionReader;
  @Mock private ConfigurationService configurationService;
  @Mock private OptimizeIndexNameService optimizeIndexNameService;

  private ReportImportService underTest;

  @BeforeEach
  void setUp() {
    final CacheConfiguration cacheConfiguration = new CacheConfiguration();
    cacheConfiguration.setMaxSize(10);
    cacheConfiguration.setDefaultTtlMillis(10_000);
    final GlobalCacheConfiguration globalCacheConfiguration = new GlobalCacheConfiguration();
    globalCacheConfiguration.setDefinitions(cacheConfiguration);
    when(configurationService.getCaches()).thenReturn(globalCacheConfiguration);
    when(optimizeIndexNameService.getIndexPrefix()).thenReturn("optimize");

    final DefinitionService definitionService =
        new DefinitionService(
            definitionReader,
            definitionAuthorizationService,
            tenantService,
            agentDefinitionReader,
            configurationService);
    underTest =
        new ReportImportService(
            reportService,
            reportWriter,
            definitionService,
            definitionAuthorizationService,
            optimizeIndexNameService);
  }

  @Test
  void shouldFailWithDefinitionDoesNotExistWhenImportingReportWithoutDefinitions() {
    // given
    final ProcessReportDataDto reportData = new ProcessReportDataDto();
    reportData.setDefinitions(Collections.emptyList());
    final SingleProcessReportDefinitionExportDto exportDto =
        new SingleProcessReportDefinitionExportDto(reportData);
    exportDto.setId("report-1");
    exportDto.setName("Empty report");
    exportDto.setSourceIndexVersion(SingleProcessReportIndex.VERSION);

    // when / then
    assertThatThrownBy(() -> underTest.validateAllReportsOrFail(null, List.of(exportDto)))
        .isInstanceOf(OptimizeImportDefinitionDoesNotExistException.class);
    verifyNoInteractions(definitionReader);
  }
}
