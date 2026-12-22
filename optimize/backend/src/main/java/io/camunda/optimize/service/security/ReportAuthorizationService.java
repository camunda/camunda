/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import io.camunda.optimize.dto.optimize.RoleType;
import io.camunda.optimize.dto.optimize.query.report.ReportDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.combined.CombinedReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.combined.CombinedReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.decision.DecisionReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.decision.SingleDecisionReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.db.reader.ReportReader;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.security.access.StoreTenantResolver;
import io.camunda.optimize.service.security.util.definition.DataSourceDefinitionAuthorizationService;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
public class ReportAuthorizationService {

  private final DataSourceDefinitionAuthorizationService definitionAuthorizationService;
  private final AuthorizedCollectionService collectionAuthorizationService;
  private final ReportReader reportReader;
  // Only present when Optimize's own store decides access, the one mode that scopes API clients to
  // their tenants. Management Identity does not.
  private final StoreTenantResolver storeTenantResolver;

  public ReportAuthorizationService(
      final DataSourceDefinitionAuthorizationService definitionAuthorizationService,
      final AuthorizedCollectionService collectionAuthorizationService,
      final ReportReader reportReader,
      final ObjectProvider<StoreTenantResolver> storeTenantResolver) {
    this.definitionAuthorizationService = definitionAuthorizationService;
    this.collectionAuthorizationService = collectionAuthorizationService;
    this.reportReader = reportReader;
    this.storeTenantResolver = storeTenantResolver.getIfAvailable();
  }

  public boolean isAuthorizedToReport(final String userId, final ReportDefinitionDto<?> report) {
    return getAuthorizedRole(userId, report).isPresent();
  }

  public Optional<RoleType> getAuthorizedRole(
      final String userId, final ReportDefinitionDto<?> report) {
    final Optional<RoleType> authorizedRole = getAuthorizedReportRole(userId, report);
    return authorizedRole.filter(role -> isAuthorizedToAccessReportDefinition(report));
  }

  private Optional<RoleType> getAuthorizedReportRole(
      final String userId, final ReportDefinitionDto<?> report) {
    RoleType role = null;
    if (report.getCollectionId() != null) {
      role =
          collectionAuthorizationService
              .getUsersCollectionResourceRole(userId, report.getCollectionId())
              .orElse(null);
    } else if (report.getData() instanceof ProcessReportDataDto
        && ((ProcessReportDataDto) report.getData()).isInstantPreviewReport()) {
      role =
          isAuthorizedToAccessProcessReportDefinition((ProcessReportDataDto) report.getData())
              ? RoleType.VIEWER
              : null;
    } else if (Optional.ofNullable(report.getOwner())
        .map(owner -> owner.equals(userId))
        .orElse(true)) {
      role = RoleType.EDITOR;
    }
    return Optional.ofNullable(role);
  }

  public boolean scopesApiClientsToTenants() {
    return storeTenantResolver != null;
  }

  public boolean isApiClientAuthorizedToAccessReportDefinition(
      final ReportDefinitionDto<?> report) {
    return !scopesApiClientsToTenants() || isAuthorizedToAccessReportDefinition(report);
  }

  public void validateApiClientAuthorizedToReportsOrFail(
      final List<? extends ReportDefinitionDto<?>> reports) {
    final List<String> notAuthorizedReportIds =
        reports.stream()
            .filter(report -> !isApiClientAuthorizedToAccessReportDefinition(report))
            .map(ReportDefinitionDto::getId)
            .toList();
    if (!notAuthorizedReportIds.isEmpty()) {
      throw new ForbiddenException(
          String.format(
              "Not authorized to the tenants of reports with IDs %s.", notAuthorizedReportIds));
    }
  }

  public boolean isAuthorizedToAccessReportDefinition(final ReportDefinitionDto<?> report) {
    final boolean authorizedToAccessDefinition;
    if (report instanceof SingleProcessReportDefinitionRequestDto) {
      final ProcessReportDataDto reportData =
          ((SingleProcessReportDefinitionRequestDto) report).getData();
      authorizedToAccessDefinition = isAuthorizedToAccessProcessReportDefinition(reportData);
    } else if (report instanceof SingleDecisionReportDefinitionRequestDto) {
      final DecisionReportDataDto reportData =
          ((SingleDecisionReportDefinitionRequestDto) report).getData();
      authorizedToAccessDefinition = isAuthorizedToAccessDecisionReportDefinition(reportData);
    } else if (report instanceof CombinedReportDefinitionRequestDto) {
      final CombinedReportDataDto reportData =
          ((CombinedReportDefinitionRequestDto) report).getData();
      authorizedToAccessDefinition =
          reportReader.getAllSingleProcessReportsForIdsOmitXml(reportData.getReportIds()).stream()
              .allMatch(r -> isAuthorizedToAccessProcessReportDefinition(r.getData()));
    } else {
      throw new OptimizeRuntimeException(
          "Unsupported report type: " + report.getClass().getSimpleName());
    }
    return authorizedToAccessDefinition;
  }

  private boolean isAuthorizedToAccessDecisionReportDefinition(
      final DecisionReportDataDto reportData) {
    if (reportData == null) {
      throw new IllegalArgumentException("reportData cannot be null");
    }

    return definitionAuthorizationService.isAuthorizedToAccessDefinition(
        reportData.getDecisionDefinitionKey(), reportData.getTenantIds());
  }

  private boolean isAuthorizedToAccessProcessReportDefinition(
      final ProcessReportDataDto reportData) {
    if (reportData == null) {
      throw new IllegalArgumentException("reportData cannot be null");
    }

    return reportData.getDefinitions().stream()
        .allMatch(
            definition ->
                definitionAuthorizationService.isAuthorizedToAccessDefinition(
                    definition.getKey(), definition.getTenantIds()));
  }
}
