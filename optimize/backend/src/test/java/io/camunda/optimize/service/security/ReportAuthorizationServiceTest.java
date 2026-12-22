/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.security.access.AccessStoreMode;
import io.camunda.optimize.service.security.access.StoreTenantResolver;
import io.camunda.optimize.service.security.util.definition.DataSourceDefinitionAuthorizationService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class ReportAuthorizationServiceTest {

  private final DataSourceDefinitionAuthorizationService definitionAuthorizationService =
      mock(DataSourceDefinitionAuthorizationService.class);

  @Test
  void shouldRejectAnApiClientWithoutTheTenantsWhenTheAccessStoreDecidesAccess() {
    // given
    final var beans = new StaticListableBeanFactory();
    beans.addBean("storeTenantResolver", mock(StoreTenantResolver.class));
    when(definitionAuthorizationService.isAuthorizedToAccessDefinition(
            any(String.class), anyList()))
        .thenReturn(false);

    // when
    final boolean authorized =
        service(beans).isApiClientAuthorizedToAccessReportDefinition(report());

    // then
    assertThat(authorized).isFalse();
  }

  @Test
  void shouldNotCheckTheTenantsOfAnApiClientWhenManagementIdentityDecidesAccess() {
    // given
    when(definitionAuthorizationService.isAuthorizedToAccessDefinition(
            any(String.class), anyList()))
        .thenReturn(false);

    // when
    final boolean authorized =
        service(new StaticListableBeanFactory())
            .isApiClientAuthorizedToAccessReportDefinition(report());

    // then
    assertThat(authorized).isTrue();
  }

  @Test
  void shouldNameTheReportsWhoseTenantsTheApiClientDoesNotHave() {
    // given
    final var beans = new StaticListableBeanFactory();
    beans.addBean("storeTenantResolver", mock(StoreTenantResolver.class));
    when(definitionAuthorizationService.isAuthorizedToAccessDefinition(
            any(String.class), anyList()))
        .thenReturn(false);
    final var report = report();
    report.setId("report-1");

    // when / then
    assertThatThrownBy(
            () -> service(beans).validateApiClientAuthorizedToReportsOrFail(List.of(report)))
        .isInstanceOf(ForbiddenException.class)
        .hasMessageContaining("report-1");
  }

  private ReportAuthorizationService service(final StaticListableBeanFactory beans) {
    return new ReportAuthorizationService(
        definitionAuthorizationService,
        mock(AuthorizedCollectionService.class),
        mock(ReportReader.class),
        new AccessStoreMode(beans.getBeanProvider(StoreTenantResolver.class)));
  }

  private static SingleProcessReportDefinitionRequestDto report() {
    final ProcessReportDataDto data = new ProcessReportDataDto();
    data.setProcessDefinitionKey("invoice-process");
    data.setTenantIds(List.of("tenant-a"));
    return new SingleProcessReportDefinitionRequestDto(data);
  }
}
