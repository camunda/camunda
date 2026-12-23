/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report;

import static io.camunda.optimize.ErrorType.TOO_MANY_BUCKETS;
import static io.camunda.optimize.dto.optimize.ReportConstants.ALL_VERSIONS;
import static io.camunda.optimize.service.util.ExceptionUtil.isTooManyBucketsException;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.stream.Collectors.mapping;

import io.camunda.optimize.MetricEnum;
import io.camunda.optimize.OptimizeMetrics;
import io.camunda.optimize.dto.optimize.DefinitionType;
import io.camunda.optimize.dto.optimize.ProcessDefinitionOptimizeDto;
import io.camunda.optimize.dto.optimize.RoleType;
import io.camunda.optimize.dto.optimize.TenantDto;
import io.camunda.optimize.dto.optimize.query.definition.DefinitionResponseDto;
import io.camunda.optimize.dto.optimize.query.report.AdditionalProcessReportEvaluationFilterDto;
import io.camunda.optimize.dto.optimize.query.report.AuthorizedReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.CombinedReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.ReportDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.ReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.SingleReportDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.SingleReportEvaluationResult;
import io.camunda.optimize.dto.optimize.query.report.combined.CombinedReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.ReportDataDefinitionDto;
import io.camunda.optimize.dto.optimize.query.report.single.SingleReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.configuration.SingleReportConfigurationDto;
import io.camunda.optimize.dto.optimize.query.report.single.filter.data.variable.VariableFilterDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessReportDataDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.ProcessVisualization;
import io.camunda.optimize.dto.optimize.query.report.single.process.SingleProcessReportDefinitionRequestDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.filter.ProcessFilterDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.EndDateGroupByDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.group.value.DateGroupByValueDto;
import io.camunda.optimize.dto.optimize.query.report.single.process.view.ProcessViewEntity;
import io.camunda.optimize.dto.optimize.query.report.single.result.ResultType;
import io.camunda.optimize.dto.optimize.query.variable.ProcessVariableNameResponseDto;
import io.camunda.optimize.dto.optimize.query.variable.VariableType;
import io.camunda.optimize.dto.optimize.rest.AuthorizedReportDefinitionResponseDto;
import io.camunda.optimize.rest.AgenticPhase2Guard;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.DefinitionService;
import io.camunda.optimize.service.db.report.interpreter.plan.process.AgentRunExecutionPlanInterpreter;
import io.camunda.optimize.service.exceptions.OptimizeException;
import io.camunda.optimize.service.exceptions.OptimizeValidationException;
import io.camunda.optimize.service.exceptions.evaluation.ReportEvaluationException;
import io.camunda.optimize.service.exceptions.evaluation.TooManyBucketsException;
import io.camunda.optimize.service.identity.CollapsedSubprocessNodesService;
import io.camunda.optimize.service.report.ReportService;
import io.camunda.optimize.service.util.ValidationHelper;
import io.camunda.optimize.service.variable.ProcessVariableService;
import io.micrometer.core.instrument.Tags;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.commons.collections4.CollectionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public abstract class ReportEvaluationHandler {

  protected final Logger logger = LoggerFactory.getLogger(getClass());

  @Value("${optimize.metrics.report-latency.enabled:true}")
  private boolean reportLatencyEnabled;

  private final ReportService reportService;
  private final SingleReportEvaluator singleReportEvaluator;
  private final CombinedReportEvaluator combinedReportEvaluator;
  private final ProcessVariableService processVariableService;
  private final DefinitionService definitionService;
  private final CollapsedSubprocessNodesService collapsedSubprocessNodesService;
  private final AgenticPhase2Guard agenticPhase2Guard;

  public ReportEvaluationHandler(
      final ReportService reportService,
      final SingleReportEvaluator singleReportEvaluator,
      final CombinedReportEvaluator combinedReportEvaluator,
      final ProcessVariableService processVariableService,
      final DefinitionService definitionService,
      final CollapsedSubprocessNodesService collapsedSubprocessNodesService,
      final AgenticPhase2Guard agenticPhase2Guard) {
    this.reportService = reportService;
    this.singleReportEvaluator = singleReportEvaluator;
    this.combinedReportEvaluator = combinedReportEvaluator;
    this.processVariableService = processVariableService;
    this.definitionService = definitionService;
    this.collapsedSubprocessNodesService = collapsedSubprocessNodesService;
    this.agenticPhase2Guard = agenticPhase2Guard;
  }

  public AuthorizedReportEvaluationResult evaluateReport(
      final ReportEvaluationInfo evaluationInfo) {
    final long startNanos = System.nanoTime();
    try {
      evaluationInfo.postFetchSavedReport(reportService);
      validateAgentInsightsReport(evaluationInfo);
      updateAndSetLatestReportDefinitionXml(evaluationInfo);
      setDataSourcesForSystemGeneratedReports(evaluationInfo);
      final RoleType currentUserRole =
          getAuthorizedRole(evaluationInfo.getUserId(), evaluationInfo.getReport())
              .orElseThrow(
                  () ->
                      new ForbiddenException(
                          String.format(
                              "User [%s] is not authorized to evaluate report [%s].",
                              evaluationInfo.getUserId(), evaluationInfo.getReport().getName())));
      final ReportEvaluationResult result;
      if (evaluationInfo.getReport().isCombined()) {
        result = evaluateCombinedReport(evaluationInfo, currentUserRole);
      } else {
        result = evaluateSingleReportWithErrorCheck(evaluationInfo, currentUserRole);
      }

      return new AuthorizedReportEvaluationResult(result, currentUserRole);
    } finally {
      if (Objects.nonNull(evaluationInfo.getReport())) {
        recordReportLatency(startNanos, evaluationInfo.getReport());
      }
    }
  }

  /** Records report latency metrics if enabled via configuration. */
  private void recordReportLatency(final long startNanos, final ReportDefinitionDto<?> report) {
    final long durationMillis = NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    final String reportName =
        Optional.ofNullable(report).map(ReportDefinitionDto::getName).orElse("Unknown");
    final String reportId =
        Optional.ofNullable(report).map(ReportDefinitionDto::getId).orElse("Unsaved");
    final String executionPlan = resolveExecutionPlanTag(report);
    logger.debug(
        "Recording report latency - reportId: {}, reportName: {}, executionPlan: {}, duration: {}ms",
        reportId,
        reportName,
        executionPlan,
        durationMillis);
    if (reportLatencyEnabled) {
      OptimizeMetrics.registerTimer(
              MetricEnum.REPORT_LATENCY_METRIC,
              Tags.of(
                  OptimizeMetrics.REPORT_ID_TAG,
                  reportId,
                  OptimizeMetrics.REPORT_NAME_TAG,
                  reportName,
                  OptimizeMetrics.EXECUTION_PLAN_TAG,
                  executionPlan))
          .record(durationMillis, MILLISECONDS);
    }
  }

  private String resolveExecutionPlanTag(final ReportDefinitionDto<?> report) {
    if (report == null || report.getData() == null) {
      return "unknown";
    }
    if (report.isCombined()) {
      return "combined";
    }
    try {
      final List<String> commandKeys = report.getData().createCommandKeys();
      if (commandKeys != null && !commandKeys.isEmpty()) {
        return commandKeys.get(0);
      }
    } catch (final Exception e) {
      logger.debug("Could not resolve execution plan tag for report [{}]", report.getId(), e);
    }
    return "unknown";
  }

  private void updateAndSetLatestReportDefinitionXml(
      final ReportEvaluationInfo reportEvaluationInfo) {
    reportService
        .updateReportDefinitionXmlIfRequiredAndReturn(reportEvaluationInfo.getReport())
        .ifPresent(reportEvaluationInfo::updateReportDefinitionXml);
  }

  /**
   * Agent insights reports and the agent run report parts ({@link
   * ProcessReportDataDto#getAgentRunOnlyParts()}) belong to agentic Phase 2: while it is switched
   * off they do not exist (404). The agent run parts are only evaluated in the seeded, non-editable
   * agent insights reports, which get the user's definitions filled in below. They are served to
   * Hub through report evaluation only, so the CSV and JSON exports reject them.
   */
  private void validateAgentInsightsReport(final ReportEvaluationInfo evaluationInfo) {
    final ReportDefinitionDto<?> report = evaluationInfo.getReport();
    if (report == null || !(report.getData() instanceof final ProcessReportDataDto data)) {
      return;
    }
    final List<String> agentRunOnlyParts = data.getAgentRunOnlyParts();
    final boolean agentRunView =
        data.getView() != null && data.getView().getEntity() == ProcessViewEntity.AGENT_RUN;
    if (data.isAgentInsightsReport() || !agentRunOnlyParts.isEmpty()) {
      agenticPhase2Guard.requireEnabled();
    }
    if (!agentRunOnlyParts.isEmpty() && !data.isAgentInsightsReport()) {
      throw new BadRequestException(
          "The report uses "
              + String.join(", ", agentRunOnlyParts)
              + ", which only the agent insights reports may use.");
    }
    if (data.isAgentInsightsReport()
        && (evaluationInfo.isCsvExport() || evaluationInfo.isJsonExport())) {
      throw new BadRequestException("Agent insights reports cannot be exported.");
    }
    // Checked before the additional filters are merged into the report, which drops variable
    // filters for variables the report does not know and would evaluate without them.
    if (agentRunView && evaluationInfo.getAdditionalFilters() != null) {
      try {
        AgentRunExecutionPlanInterpreter.validateFilters(
            Optional.ofNullable(evaluationInfo.getAdditionalFilters().getFilter())
                .orElse(List.of()));
      } catch (final OptimizeValidationException e) {
        throw new BadRequestException(e.getMessage(), e);
      }
    }
  }

  private void setDataSourcesForSystemGeneratedReports(
      final ReportEvaluationInfo reportEvaluationInfo) {
    // Overwrite tenant selection for management and instant reports to ensure reports are always
    // evaluating data
    // from all tenants the given definition currently exists on
    if (reportEvaluationInfo.getReport().getData()
        instanceof final ProcessReportDataDto processReportData) {
      if (processReportData.isAgenticControlReport()
          || processReportData.isBusinessValueReport()
          || processReportData.isAgentInsightsReport()) {
        final List<ReportDataDefinitionDto> scopedDefinitions =
            Optional.ofNullable(reportEvaluationInfo.getAdditionalFilters())
                .map(AdditionalProcessReportEvaluationFilterDto::getDefinitions)
                .orElse(List.of());

        if (!scopedDefinitions.isEmpty()) {
          // L1: one or more processes selected — validate tenant access for each and combine.
          // The versions requested by the caller (e.g. a specific version selected in the
          // Agentic Control Plane version filter) are preserved; an empty version list falls
          // back to ALL_VERSIONS to keep the previous "all versions" behavior.
          final List<ReportDataDefinitionDto> validatedDefs =
              scopedDefinitions.stream()
                  .flatMap(
                      scopedDef ->
                          definitionService
                              .getDefinitionWithAvailableTenants(
                                  DefinitionType.PROCESS,
                                  scopedDef.getKey(),
                                  reportEvaluationInfo.getUserId())
                              .stream()
                              .map(
                                  def ->
                                      toReportDataDefinitionDto(
                                          def, scopedDef.getVersions(), scopedDef.getTenantIds())))
                  .toList();
          applyNamesFromResolvedTenants(validatedDefs, reportEvaluationInfo.getUserId());
          processReportData.setDefinitions(validatedDefs);
          // Heatmap tiles render on top of the BPMN diagram, so the frontend needs the definition
          // XML in the report configuration. Unlike normal reports, agentic reports are stored with
          // an empty definition list, so the XML is never persisted; and the standard XML refresh
          // in updateAndSetLatestReportDefinitionXml runs before the definitions are injected here.
          // Load and set it now so the diagram is available at render time.
          populateHeatmapXml(processReportData, validatedDefs);
        } else {
          // L0: no process selected — fetch all fully-imported definitions
          processReportData.setDefinitions(
              allFullyImportedProcessDefinitions(reportEvaluationInfo.getUserId()));
        }
      } else if (processReportData.isManagementReport()) {
        processReportData.setDefinitions(
            allFullyImportedProcessDefinitions(reportEvaluationInfo.getUserId()));
      } else if (processReportData.isInstantPreviewReport()
          && !reportEvaluationInfo.isSharedReport()) {
        // Same logic as above, but just for the single process definition in the report
        final String key =
            ((SingleReportDataDto) reportEvaluationInfo.getReport().getData()).getDefinitionKey();
        processReportData.setDefinitions(
            definitionService
                .getDefinitionWithAvailableTenants(
                    DefinitionType.PROCESS, key, reportEvaluationInfo.getUserId())
                .stream()
                .map(this::toReportDataDefinitionDto)
                .toList());
      }
    }
  }

  private void populateHeatmapXml(
      final ProcessReportDataDto processReportData,
      final List<ReportDataDefinitionDto> definitions) {
    if (processReportData.getVisualization() != ProcessVisualization.HEAT
        || definitions.isEmpty()) {
      return;
    }
    final ReportDataDefinitionDto primaryDefinition = definitions.get(0);
    definitionService
        .getDefinitionWithXmlAsService(
            DefinitionType.PROCESS,
            primaryDefinition.getKey(),
            primaryDefinition.getVersions(),
            primaryDefinition.getTenantIds())
        .map(ProcessDefinitionOptimizeDto.class::cast)
        .map(ProcessDefinitionOptimizeDto::getBpmn20Xml)
        .ifPresent(xml -> processReportData.getConfiguration().setXml(xml));
  }

  private List<ReportDataDefinitionDto> allFullyImportedProcessDefinitions(final String userId) {
    return definitionService.getFullyImportedDefinitions(DefinitionType.PROCESS, userId).stream()
        .map(this::toReportDataDefinitionDto)
        .toList();
  }

  /**
   * {@code getDefinitionWithAvailableTenants} picks the definition name across all tenants before
   * authorization narrows the tenant list, so the name can come from a tenant the user cannot see.
   * Re-resolve each name within the definition's resolved tenants only, with one lookup per
   * distinct tenant set rather than per definition; without a match the name is cleared and labels
   * fall back to the process id.
   */
  private void applyNamesFromResolvedTenants(
      final List<ReportDataDefinitionDto> definitions, final String userId) {
    definitions.stream()
        .collect(Collectors.groupingBy(definition -> new HashSet<>(definition.getTenantIds())))
        .forEach(
            (tenantIds, definitionsInTenants) -> {
              final Map<String, String> namesByKey =
                  definitionService
                      .getFullyImportedDefinitions(
                          DefinitionType.PROCESS,
                          definitionsInTenants.stream()
                              .map(ReportDataDefinitionDto::getKey)
                              .collect(Collectors.toSet()),
                          new ArrayList<>(tenantIds),
                          userId)
                      .stream()
                      .filter(definition -> definition.getName() != null)
                      .collect(
                          Collectors.toMap(
                              DefinitionResponseDto::getKey,
                              DefinitionResponseDto::getName,
                              (first, second) -> first));
              definitionsInTenants.forEach(
                  definition -> {
                    final String name = namesByKey.get(definition.getKey());
                    definition.setName(name);
                    definition.setDisplayName(name);
                  });
            });
  }

  private ReportDataDefinitionDto toReportDataDefinitionDto(final DefinitionResponseDto def) {
    return toReportDataDefinitionDto(def, List.of(ALL_VERSIONS));
  }

  private ReportDataDefinitionDto toReportDataDefinitionDto(
      final DefinitionResponseDto def, final List<String> versions) {
    return toReportDataDefinitionDto(def, versions, null);
  }

  private ReportDataDefinitionDto toReportDataDefinitionDto(
      final DefinitionResponseDto def,
      final List<String> versions,
      final List<String> requestedTenantIds) {
    final List<String> resolvedVersions =
        versions == null || versions.isEmpty() ? List.of(ALL_VERSIONS) : versions;
    final List<String> availableTenantIds =
        def.getTenants().stream().map(TenantDto::getId).toList();
    // An unscoped definition deserializes tenantIds to DEFAULT_TENANT_IDS ([null]); treat that (and
    // any all-null list) as "no scope" so unscoped/agentic reports keep all available tenants.
    final Set<String> scopedTenantIds =
        requestedTenantIds == null
            ? Set.of()
            : requestedTenantIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
    final List<String> resolvedTenantIds =
        scopedTenantIds.isEmpty()
            ? availableTenantIds
            : availableTenantIds.stream().filter(scopedTenantIds::contains).toList();
    return new ReportDataDefinitionDto(
        def.getKey(), def.getName(), resolvedVersions, resolvedTenantIds, def.getName());
  }

  private CombinedReportEvaluationResult evaluateCombinedReport(
      final ReportEvaluationInfo evaluationInfo, final RoleType currentUserRole) {
    final var combinedReportDefinitionDto =
        (CombinedReportDefinitionRequestDto) evaluationInfo.getReport();
    ValidationHelper.validateCombinedReportDefinition(combinedReportDefinitionDto, currentUserRole);
    evaluationInfo
        .getPagination()
        .ifPresent(
            pagination -> {
              if (pagination.getLimit() != null || pagination.getOffset() != null) {
                throw new OptimizeValidationException(
                    "Pagination cannot be applied to combined reports");
              }
            });
    final List<SingleProcessReportDefinitionRequestDto> singleReportDefinitions =
        getAuthorizedSingleReportDefinitions(evaluationInfo);
    final AtomicReference<Class<?>> singleReportResultType = new AtomicReference<>();
    final List<SingleReportEvaluationResult<?>> resultList =
        combinedReportEvaluator
            .evaluate(singleReportDefinitions, evaluationInfo.getTimezone())
            .stream()
            .filter(this::isProcessMapOrNumberResult)
            .filter(
                singleReportResult ->
                    singleReportResult
                            .getFirstCommandResult()
                            .getClass()
                            .equals(singleReportResultType.get())
                        || singleReportResultType.compareAndSet(
                            null, singleReportResult.getFirstCommandResult().getClass()))
            .collect(Collectors.toList());
    final long instanceCount =
        combinedReportEvaluator.evaluateCombinedReportInstanceCount(singleReportDefinitions);
    return new CombinedReportEvaluationResult(
        resultList, instanceCount, combinedReportDefinitionDto);
  }

  private boolean isProcessMapOrNumberResult(final SingleReportEvaluationResult<?> reportResult) {
    final ResultType resultType = reportResult.getFirstCommandResult().getType();
    return ResultType.MAP.equals(resultType) || ResultType.NUMBER.equals(resultType);
  }

  private List<SingleProcessReportDefinitionRequestDto> getAuthorizedSingleReportDefinitions(
      final ReportEvaluationInfo evaluationInfo) {
    final var combinedReportDefinitionDto =
        (CombinedReportDefinitionRequestDto) evaluationInfo.getReport();
    final String userId = evaluationInfo.getUserId();
    final List<String> singleReportIds = combinedReportDefinitionDto.getData().getReportIds();
    final List<SingleProcessReportDefinitionRequestDto> foundSingleReports =
        reportService.getAllSingleProcessReportsForIdsOmitXml(singleReportIds).stream()
            .filter(reportDefinition -> getAuthorizedRole(userId, reportDefinition).isPresent())
            .peek(reportDefinition -> applyEvaluationOverrides(evaluationInfo, reportDefinition))
            .collect(Collectors.toList());

    if (foundSingleReports.size() != singleReportIds.size()) {
      throw new OptimizeValidationException(
          "Some of the single reports contained in the combined report with id ["
              + combinedReportDefinitionDto.getId()
              + "] could not be found");
    }
    return foundSingleReports;
  }

  /** Checks if the user is allowed to see the given report. */
  protected abstract Optional<RoleType> getAuthorizedRole(
      final String userId, final ReportDefinitionDto<?> report);

  private ReportEvaluationResult evaluateSingleReportWithErrorCheck(
      final ReportEvaluationInfo evaluationInfo, final RoleType currentUserRole) {
    applyEvaluationOverrides(evaluationInfo, evaluationInfo.getReport());
    addHiddenFlowNodeIds(evaluationInfo);
    try {
      final ReportEvaluationContext<SingleReportDefinitionDto<SingleReportDataDto>> context =
          ReportEvaluationContext.fromReportEvaluation(evaluationInfo);
      return singleReportEvaluator.evaluate(context);
    } catch (final OptimizeException | OptimizeValidationException e) {
      final var authorizedReportDefinitionDto =
          new AuthorizedReportDefinitionResponseDto(evaluationInfo.getReport(), currentUserRole);
      throw new ReportEvaluationException(authorizedReportDefinitionDto, e);
    } catch (final RuntimeException e) {
      if (isTooManyBucketsException(e)) {
        final var authorizedReportDefinitionDto =
            new AuthorizedReportDefinitionResponseDto(evaluationInfo.getReport(), currentUserRole);
        OptimizeMetrics.recordError(TOO_MANY_BUCKETS);
        throw new TooManyBucketsException(authorizedReportDefinitionDto, e);
      } else {
        throw e;
      }
    }
  }

  private void applyEvaluationOverrides(
      final ReportEvaluationInfo evaluationInfo, final ReportDefinitionDto<?> reportDefinition) {
    if (evaluationInfo.isSharedReport()) {
      addAdditionalFiltersForReport(reportDefinition, evaluationInfo.getAdditionalFilters());
    } else {
      addAdditionalFiltersForAuthorizedReport(
          evaluationInfo.getUserId(), reportDefinition, evaluationInfo.getAdditionalFilters());
    }
    overrideGroupByDateUnit(reportDefinition, evaluationInfo.getAdditionalFilters());
  }

  private void addHiddenFlowNodeIds(final ReportEvaluationInfo evaluationInfo) {
    if (evaluationInfo.getReport().getData()
            instanceof final ProcessReportDataDto processReportDataDto
        && processReportDataDto.getVisualization() == ProcessVisualization.HEAT
        && Optional.ofNullable(processReportDataDto.getConfiguration())
            .map(SingleReportConfigurationDto::getXml)
            .isPresent()) {
      evaluationInfo.setHiddenFlowNodeIds(
          collapsedSubprocessNodesService.getCollapsedSubprocessNodeIdsForReport(
              processReportDataDto));
    }
  }

  private void addAdditionalFiltersForAuthorizedReport(
      final String userId,
      final ReportDefinitionDto<?> reportDefinitionDto,
      final AdditionalProcessReportEvaluationFilterDto additionalFilters) {
    addAdditionalFiltersForReport(
        reportDefinitionDto,
        additionalFilters,
        () ->
            processVariableService.getVariableNamesForAuthorizedReports(
                userId, Collections.singletonList(reportDefinitionDto.getId())));
  }

  private void addAdditionalFiltersForReport(
      final ReportDefinitionDto<?> reportDefinitionDto,
      final AdditionalProcessReportEvaluationFilterDto additionalFilters) {
    addAdditionalFiltersForReport(
        reportDefinitionDto,
        additionalFilters,
        () ->
            processVariableService.getVariableNamesForReports(
                Collections.singletonList(reportDefinitionDto.getId())));
  }

  private void addAdditionalFiltersForReport(
      final ReportDefinitionDto<?> reportDefinitionDto,
      final AdditionalProcessReportEvaluationFilterDto additionalFilters,
      final Supplier<List<ProcessVariableNameResponseDto>> varNameSupplier) {
    if (additionalFilters != null && !CollectionUtils.isEmpty(additionalFilters.getFilter())) {
      if (reportDefinitionDto
          instanceof final SingleProcessReportDefinitionRequestDto definitionDto) {
        final EnumMap<VariableType, Set<String>> variableFiltersByTypeForReport;
        // We only fetch the variable filter values if a variable filter is present
        if (additionalFilters.getFilter().stream()
            .anyMatch(filter -> filter.getData() instanceof VariableFilterDataDto)) {
          variableFiltersByTypeForReport =
              varNameSupplier.get().stream()
                  .collect(
                      Collectors.groupingBy(
                          ProcessVariableNameResponseDto::getType,
                          () -> new EnumMap<>(VariableType.class),
                          mapping(ProcessVariableNameResponseDto::getName, Collectors.toSet())));
        } else {
          variableFiltersByTypeForReport = new EnumMap<>(VariableType.class);
        }

        final List<ProcessFilterDto<?>> additionalFiltersToApply =
            additionalFilters.getFilter().stream()
                .filter(
                    additionalFilter -> {
                      if (additionalFilter.getData()
                          instanceof final VariableFilterDataDto<?> filterData) {
                        final Set<String> variableNamesForType =
                            variableFiltersByTypeForReport.getOrDefault(
                                filterData.getType(), Collections.emptySet());
                        return variableNamesForType.contains(filterData.getName());
                      }
                      return true;
                    })
                .collect(Collectors.toList());

        final List<ProcessFilterDto<?>> existingFilter = definitionDto.getData().getFilter();
        if (existingFilter != null) {
          existingFilter.addAll(additionalFiltersToApply);
        } else {
          definitionDto.getData().setFilter(additionalFiltersToApply);
        }
      } else {
        logger.debug(
            "Cannot add additional filters to report [{}] as it is not a process report",
            reportDefinitionDto.getId());
      }
    }
  }

  private void overrideGroupByDateUnit(
      final ReportDefinitionDto<?> reportDefinitionDto,
      final AdditionalProcessReportEvaluationFilterDto additionalFilters) {
    if (additionalFilters == null || additionalFilters.getGroupByDateUnit() == null) {
      return;
    }
    if (!(reportDefinitionDto
        instanceof final SingleProcessReportDefinitionRequestDto definitionDto)) {
      return;
    }
    if (definitionDto.getData().getGroupBy() instanceof final EndDateGroupByDto endDateGroupBy
        && endDateGroupBy.getValue() instanceof final DateGroupByValueDto dateValue) {
      dateValue.setUnit(additionalFilters.getGroupByDateUnit());
    }
  }
}
