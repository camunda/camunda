/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.export;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.rest.pagination.PaginationDto;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.db.report.PlainReportEvaluationHandler;
import io.camunda.optimize.service.report.ReportService;
import io.camunda.optimize.service.security.ReportAuthorizationService;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

class JsonReportResultExportServiceTest {

  @Test
  void shouldNotEvaluateAReportWhoseTenantsTheApiClientDoesNotHave() {
    // given
    final var evaluationHandler = mock(PlainReportEvaluationHandler.class);
    final var reportService = mock(ReportService.class);
    final var reportAuthorizationService = mock(ReportAuthorizationService.class);
    final var report = new SingleProcessReportDefinitionRequestDto(new ProcessReportDataDto());
    doReturn(report).when(reportService).getReportDefinition("report-1");
    doThrow(new ForbiddenException("denied"))
        .when(reportAuthorizationService)
        .validateApiClientAuthorizedToReportsOrFail(List.of(report));
    final var underTest =
        new JsonReportResultExportService(
            evaluationHandler, reportService, reportAuthorizationService);

    // when / then
    assertThatThrownBy(
            () ->
                underTest.getJsonForEvaluatedReportResult(
                    "report-1", ZoneId.of("UTC"), new PaginationDto(10, 0)))
        .isInstanceOf(ForbiddenException.class);
    verify(evaluationHandler, never()).evaluateReport(any());
  }
}
