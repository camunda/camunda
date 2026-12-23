/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.rest.pagination.PaginationScrollableRequestDto;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.SettingsService;
import io.camunda.optimize.service.collection.CollectionScopeService;
import io.camunda.optimize.service.collection.CollectionService;
import io.camunda.optimize.service.dashboard.DashboardService;
import io.camunda.optimize.service.definition.ProcessDefinitionDeletionRequestService;
import io.camunda.optimize.service.entities.EntityExportService;
import io.camunda.optimize.service.entities.EntityImportService;
import io.camunda.optimize.service.export.JsonReportResultExportService;
import io.camunda.optimize.service.report.ReportService;
import io.camunda.optimize.service.variable.ProcessVariableLabelService;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

public class PublicApiRestServiceExportTest {

  private final JsonReportResultExportService exportService =
      mock(JsonReportResultExportService.class);

  @SuppressWarnings("unchecked")
  private final PublicApiRestService underTest =
      new PublicApiRestService(
          exportService,
          mock(EntityExportService.class),
          mock(EntityImportService.class),
          mock(ReportService.class),
          mock(DashboardService.class),
          mock(ProcessVariableLabelService.class),
          mock(SettingsService.class),
          mock(CollectionService.class),
          mock(CollectionScopeService.class),
          mock(ProcessDefinitionDeletionRequestService.class),
          (ObjectProvider<CamundaAuthenticationProvider>) mock(ObjectProvider.class));

  @Test
  public void shouldKeepTheNotFoundReasonWhenExportingAnUnknownReport() throws Exception {
    // given
    final NotFoundException notFound = new NotFoundException("Report does not exist");
    when(exportService.getJsonForEvaluatedReportResult(eq("missing-report"), any(), any()))
        .thenThrow(notFound);

    // when / then
    assertThatThrownBy(
            () ->
                underTest.exportReportData("missing-report", new PaginationScrollableRequestDto()))
        .isSameAs(notFound);
  }
}
