/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.search;

import static io.camunda.gateway.mapping.http.RequestMapper.getResult;
import static io.camunda.gateway.mapping.http.search.SearchQueryFilterMapper.toIncidentFilter;
import static io.camunda.gateway.mapping.http.search.SearchQueryFilterMapper.toProcessDefinitionInstanceVersionStatisticsFilter;
import static io.camunda.gateway.mapping.http.search.SearchQueryFilterMapper.toProcessInstanceFilter;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.*;
import static io.camunda.gateway.mapping.http.validator.RequestValidator.validate;
import static io.camunda.gateway.mapping.http.validator.RequestValidator.validateDate;

import io.camunda.gateway.mapping.http.validator.RequestValidator;
import io.camunda.gateway.protocol.model.*;
import io.camunda.gateway.protocol.model.ElementInstanceEffectiveVariableSearchQueryRequest;
import io.camunda.search.entities.ProcessInstanceEntity.ProcessInstanceState;
import io.camunda.search.filter.ClusterVariableFilter;
import io.camunda.search.filter.FilterBase;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.filter.ProcessDefinitionStatisticsFilter;
import io.camunda.search.filter.UsageMetricsFilter;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.query.AgentDefinitionQuery;
import io.camunda.search.query.AgentInstanceHistoryQuery;
import io.camunda.search.query.AgentInstanceQuery;
import io.camunda.search.query.AuditLogQuery;
import io.camunda.search.query.AuthorizationQuery;
import io.camunda.search.query.BatchOperationItemQuery;
import io.camunda.search.query.BatchOperationQuery;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.ClusterVariableQuery;
import io.camunda.search.query.CorrelatedMessageSubscriptionQuery;
import io.camunda.search.query.DecisionDefinitionQuery;
import io.camunda.search.query.DecisionInstanceQuery;
import io.camunda.search.query.DecisionRequirementsQuery;
import io.camunda.search.query.DeployedResourceQuery;
import io.camunda.search.query.ElementInstanceWaitStateQuery;
import io.camunda.search.query.FlowNodeInstanceQuery;
import io.camunda.search.query.GlobalListenerQuery;
import io.camunda.search.query.GroupMemberQuery;
import io.camunda.search.query.GroupQuery;
import io.camunda.search.query.IncidentQuery;
import io.camunda.search.query.JobErrorStatisticsQuery;
import io.camunda.search.query.JobQuery;
import io.camunda.search.query.MappingRuleQuery;
import io.camunda.search.query.MessageSubscriptionQuery;
import io.camunda.search.query.ProcessDefinitionQuery;
import io.camunda.search.query.ProcessInstanceQuery;
import io.camunda.search.query.RoleMemberQuery;
import io.camunda.search.query.RoleQuery;
import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.search.query.TenantMemberQuery;
import io.camunda.search.query.TenantQuery;
import io.camunda.search.query.TypedSearchQueryBuilder;
import io.camunda.search.query.UsageMetricsQuery;
import io.camunda.search.query.UserQuery;
import io.camunda.search.query.UserTaskQuery;
import io.camunda.search.query.VariableHistoryItemQuery;
import io.camunda.search.query.VariableNameQuery;
import io.camunda.search.query.VariableQuery;
import io.camunda.search.sort.SortOption;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.zeebe.util.Either;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ProblemDetail;

public final class SearchQueryRequestMapper {

  public static final AdvancedStringFilter EMPTY_ADVANCED_STRING_FILTER =
      AdvancedStringFilter.Builder.create().build();
  public static final BasicStringFilter EMPTY_BASIC_STRING_FILTER =
      BasicStringFilter.Builder.create().build();
  public static final io.camunda.gateway.protocol.model.ProcessInstanceFilter
      EMPTY_PROCESS_INSTANCE_FILTER =
          io.camunda.gateway.protocol.model.ProcessInstanceFilter.Builder.create().build();
  public static final io.camunda.gateway.protocol.model.DecisionInstanceFilter
      EMPTY_DECISION_INSTANCE_FILTER =
          io.camunda.gateway.protocol.model.DecisionInstanceFilter.Builder.create().build();
  public static final io.camunda.gateway.protocol.model.JobFilter EMPTY_JOB_FILTER =
      io.camunda.gateway.protocol.model.JobFilter.Builder.create().build();

  // Together these bound the cost of one search with variables, which grows with names x tasks:
  // the store looks up every name on every scope of every task of the page in one query, and each
  // value is a preview of up to 8,191 characters, so at these limits a response can already carry
  // about 8 MB of variable values. Raising either one raises the memory, the store load and the
  // latency of a single request accordingly.
  private static final int MAX_INCLUDE_VARIABLES = 10;
  private static final int MAX_PAGE_LIMIT_WITH_INCLUDE_VARIABLES = 100;

  private SearchQueryRequestMapper() {}

  public static Either<ProblemDetail, UsageMetricsQuery> toUsageMetricsQuery(
      final String startTime,
      final String endTime,
      final String tenantId,
      final boolean withTenants) {
    return getResult(
        validate(
            violations -> {
              if (StringUtils.isAnyBlank(startTime, endTime)) {
                violations.add("The startTime and endTime must both be specified");
              }
              final var startDateTime = validateDate(startTime, "startTime", violations);
              final var endDateTime = validateDate(endTime, "endTime", violations);
              if (startDateTime != null
                  && endDateTime != null
                  && !endDateTime.isAfter(startDateTime)) {
                violations.add("The endTime must be after startTime");
              }
            }),
        () ->
            new UsageMetricsQuery.Builder()
                .filter(
                    new UsageMetricsFilter.Builder()
                        .startTime(SearchQueryFilterMapper.toOffsetDateTime(startTime))
                        .endTime(SearchQueryFilterMapper.toOffsetDateTime(endTime))
                        .tenantId(tenantId)
                        .withTenants(withTenants)
                        .build())
                .build());
  }

  public static Either<ProblemDetail, io.camunda.search.query.GlobalJobStatisticsQuery>
      toGlobalJobStatisticsQuery(
          final OffsetDateTime from, final OffsetDateTime to, final String jobType) {
    final var filter = SearchQueryFilterMapper.toGlobalJobStatisticsFilter(from, to, jobType);

    if (filter.isLeft()) {
      final var problem = RequestValidator.createProblemDetail(filter.getLeft());
      if (problem.isPresent()) {
        return Either.left(problem.get());
      }
    }
    return Either.right(
        SearchQueryBuilders.globalJobStatisticsSearchQuery().filter(filter.get()).build());
  }

  public static Either<ProblemDetail, io.camunda.search.query.JobTypeStatisticsQuery>
      toJobTypeStatisticsQuery(
          final io.camunda.gateway.protocol.model.JobTypeStatisticsQuery request) {
    final Either<List<String>, SearchQueryPage> page = toSearchQueryPage(request.getPage());
    final var filter = SearchQueryFilterMapper.toJobTypeStatisticsFilter(request.getFilter());
    return buildSearchQuery(
        filter, Either.right(null), page, SearchQueryBuilders::jobTypeStatisticsSearchQuery);
  }

  public static Either<ProblemDetail, io.camunda.search.query.JobWorkerStatisticsQuery>
      toJobWorkerStatisticsQuery(
          final io.camunda.gateway.protocol.model.JobWorkerStatisticsQuery request) {
    final Either<List<String>, SearchQueryPage> page = toSearchQueryPage(request.getPage());
    final var filter = SearchQueryFilterMapper.toJobWorkerStatisticsFilter(request.getFilter());
    return buildSearchQuery(
        filter, Either.right(null), page, SearchQueryBuilders::jobWorkerStatisticsSearchQuery);
  }

  public static Either<ProblemDetail, io.camunda.search.query.JobTimeSeriesStatisticsQuery>
      toJobTimeSeriesStatisticsQuery(
          final io.camunda.gateway.protocol.model.JobTimeSeriesStatisticsQuery request) {
    final Either<List<String>, SearchQueryPage> page = toSearchQueryPage(request.getPage());
    final var filter = SearchQueryFilterMapper.toJobTimeSeriesStatisticsFilter(request.getFilter());
    return buildSearchQuery(
        filter, Either.right(null), page, SearchQueryBuilders::jobTimeSeriesStatisticsSearchQuery);
  }

  public static Either<ProblemDetail, JobErrorStatisticsQuery> toJobErrorStatisticsQuery(
      final io.camunda.gateway.protocol.model.JobErrorStatisticsQuery request) {
    final Either<List<String>, SearchQueryPage> page = toSearchQueryPage(request.getPage());
    final var filter = SearchQueryFilterMapper.toJobErrorStatisticsFilter(request.getFilter());
    return buildSearchQuery(
        filter, Either.right(null), page, SearchQueryBuilders::jobErrorStatisticsSearchQuery);
  }

  public static Either<ProblemDetail, ProcessDefinitionQuery> toProcessDefinitionQuery(
      final io.camunda.gateway.protocol.model.simple.@Nullable ProcessDefinitionSearchQuery query) {
    return toProcessDefinitionQuery(
        query == null
            ? null
            : ProcessDefinitionSearchQuery.Builder.create()
                .filter(SimpleSearchQueryMapper.toProcessDefinitionFilter(query.getFilter()))
                .page(SimpleSearchQueryMapper.toPageRequest(query.getPage()))
                .sort(query.getSort() == null ? List.of() : query.getSort())
                .build());
  }

  public static Either<ProblemDetail, ProcessDefinitionQuery> toProcessDefinitionQuery(
      final @Nullable ProcessDefinitionSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.processDefinitionSearchQuery().build());
    }

    // Validate isLatestVersion constraints
    final var isLatestVersionValidation =
        validateProcessDefinitionIsLatestVersionConstraints(request);
    if (isLatestVersionValidation.isLeft()) {
      return Either.left(isLatestVersionValidation.getLeft());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromProcessDefinitionSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::processDefinition,
            SearchQuerySortRequestMapper::applyProcessDefinitionSortField);
    final var filter = SearchQueryFilterMapper.toProcessDefinitionFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::processDefinitionSearchQuery);
  }

  public static Either<ProblemDetail, ProcessDefinitionStatisticsFilter>
      toProcessDefinitionStatisticsQuery(
          final long processDefinitionKey, final ProcessDefinitionElementStatisticsQuery request) {
    if (request == null) {
      return Either.right(
          new ProcessDefinitionStatisticsFilter.Builder(processDefinitionKey).build());
    }
    final var filter =
        SearchQueryFilterMapper.toProcessDefinitionStatisticsFilter(
            processDefinitionKey, request.getFilter());

    if (filter.isLeft()) {
      final var problem = RequestValidator.createProblemDetail(filter.getLeft());
      if (problem.isPresent()) {
        return Either.left(problem.get());
      }
    }
    return Either.right(filter.get());
  }

  public static Either<ProblemDetail, ProcessInstanceQuery> toProcessInstanceQuery(
      final io.camunda.gateway.protocol.model.simple.@Nullable ProcessInstanceSearchQuery query) {
    return toProcessInstanceQuery(
        query == null
            ? null
            : ProcessInstanceSearchQuery.Builder.create()
                .filter(SimpleSearchQueryMapper.toProcessInstanceFilter(query.getFilter()))
                .page(SimpleSearchQueryMapper.toPageRequest(query.getPage()))
                .sort(query.getSort() == null ? List.of() : query.getSort())
                .build());
  }

  public static Either<ProblemDetail, ProcessInstanceQuery> toProcessInstanceQuery(
      final @Nullable ProcessInstanceSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.processInstanceSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromProcessInstanceSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::processInstance,
            SearchQuerySortRequestMapper::applyProcessInstanceSortField);
    final var filter = toProcessInstanceFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::processInstanceSearchQuery);
  }

  public static Either<ProblemDetail, AgentDefinitionQuery> toAgentDefinitionQuery(
      final @Nullable AgentDefinitionSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.agentDefinitionSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromAgentDefinitionSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::agentDefinition,
            SearchQuerySortRequestMapper::applyAgentDefinitionSortField);
    final var filter = SearchQueryFilterMapper.toAgentDefinitionFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::agentDefinitionSearchQuery);
  }

  public static Either<ProblemDetail, AgentInstanceQuery> toAgentInstanceQuery(
      final AgentInstanceSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.agentInstanceSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromAgentInstanceSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::agentInstance,
            SearchQuerySortRequestMapper::applyAgentInstanceSortField);
    final var filter = SearchQueryFilterMapper.toAgentInstanceFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::agentInstanceSearchQuery);
  }

  public static Either<ProblemDetail, CaseQuery> toCaseQuery(
      final io.camunda.gateway.protocol.model.@Nullable CaseSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.caseSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromCaseSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::caseSort,
            SearchQuerySortRequestMapper::applyCaseSortField);
    final var filter = SearchQueryFilterMapper.toCaseFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::caseSearchQuery);
  }

  public static Either<ProblemDetail, AgentInstanceHistoryQuery> toAgentInstanceHistoryQuery(
      final AgentInstanceHistorySearchQuery request, final long agentInstanceKey) {
    if (request == null) {
      final var filter =
          SearchQueryFilterMapper.toAgentInstanceHistoryFilter(null, agentInstanceKey);
      return buildSearchQuery(
          filter,
          Either.right(null),
          Either.right(null),
          SearchQueryBuilders::agentInstanceHistorySearchQuery);
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromAgentInstanceHistorySearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::agentInstanceHistory,
            SearchQuerySortRequestMapper::applyAgentInstanceHistorySortField);
    final var filter =
        SearchQueryFilterMapper.toAgentInstanceHistoryFilter(request.getFilter(), agentInstanceKey);
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::agentInstanceHistorySearchQuery);
  }

  public static Either<ProblemDetail, JobQuery> toJobQuery(final JobSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.jobSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromJobSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::job,
            SearchQuerySortRequestMapper::applyJobSortField);
    final var filter = SearchQueryFilterMapper.toJobFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::jobSearchQuery);
  }

  public static Either<ProblemDetail, RoleQuery> toRoleQuery(final RoleSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.roleSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromRoleSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::role,
            SearchQuerySortRequestMapper::applyRoleSortField);
    final var filter = SearchQueryFilterMapper.toRoleFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::roleSearchQuery);
  }

  public static Either<ProblemDetail, RoleMemberQuery> toRoleMemberQuery(
      final @Nullable RoleUserSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.roleMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromRoleUserSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::roleMember,
            SearchQuerySortRequestMapper::applyRoleUserSortField);
    final var filter = SearchQueryFilterMapper.toRoleUserFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::roleMemberSearchQuery);
  }

  public static Either<ProblemDetail, RoleMemberQuery> toRoleMemberQuery(
      final @Nullable RoleGroupSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.roleMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromRoleGroupSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::roleMember,
            SearchQuerySortRequestMapper::applyRoleGroupSortField);
    final var filter = FilterBuilders.roleMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::roleMemberSearchQuery);
  }

  public static Either<ProblemDetail, RoleMemberQuery> toRoleMemberQuery(
      final @Nullable RoleClientSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.roleMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromRoleClientSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::roleMember,
            SearchQuerySortRequestMapper::applyRoleClientSortField);
    final var filter = FilterBuilders.roleMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::roleMemberSearchQuery);
  }

  public static Either<ProblemDetail, GroupQuery> toGroupQuery(
      final @Nullable GroupSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.groupSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromGroupSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::group,
            SearchQuerySortRequestMapper::applyGroupSortField);
    final var filter = SearchQueryFilterMapper.toGroupFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::groupSearchQuery);
  }

  public static Either<ProblemDetail, GroupMemberQuery> toGroupMemberQuery(
      final @Nullable GroupUserSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.groupMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromGroupUserSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::groupMember,
            SearchQuerySortRequestMapper::applyGroupUserSortField);
    final var filter = FilterBuilders.groupMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::groupMemberSearchQuery);
  }

  public static Either<ProblemDetail, GroupMemberQuery> toGroupMemberQuery(
      final @Nullable GroupClientSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.groupMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromGroupClientSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::groupMember,
            SearchQuerySortRequestMapper::applyGroupClientSortField);
    final var filter = FilterBuilders.groupMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::groupMemberSearchQuery);
  }

  public static Either<ProblemDetail, TenantQuery> toTenantQuery(
      final @Nullable TenantSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.tenantSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromTenantSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::tenant,
            SearchQuerySortRequestMapper::applyTenantSortField);
    final var filter = SearchQueryFilterMapper.toTenantFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::tenantSearchQuery);
  }

  public static Either<ProblemDetail, TenantMemberQuery> toTenantMemberQuery(
      final @Nullable TenantGroupSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.tenantMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromTenantGroupSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::tenantMember,
            SearchQuerySortRequestMapper::applyTenantGroupSortField);
    final var filter = FilterBuilders.tenantMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::tenantMemberSearchQuery);
  }

  public static Either<ProblemDetail, TenantMemberQuery> toTenantMemberQuery(
      final @Nullable TenantUserSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.tenantMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromTenantUserSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::tenantMember,
            SearchQuerySortRequestMapper::applyTenantUserSortField);
    final var filter = FilterBuilders.tenantMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::tenantMemberSearchQuery);
  }

  public static Either<ProblemDetail, TenantMemberQuery> toTenantMemberQuery(
      final @Nullable TenantClientSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.tenantMemberSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromTenantClientSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::tenantMember,
            SearchQuerySortRequestMapper::applyTenantClientSortField);
    final var filter = FilterBuilders.tenantMember().build();
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::tenantMemberSearchQuery);
  }

  public static Either<ProblemDetail, MappingRuleQuery> toMappingRuleQuery(
      final @Nullable MappingRuleSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.mappingRuleSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromMappingRuleSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::mappingRule,
            SearchQuerySortRequestMapper::applyMappingRuleSortField);
    final var filter = SearchQueryFilterMapper.toMappingRuleFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::mappingRuleSearchQuery);
  }

  public static Either<ProblemDetail, DecisionDefinitionQuery> toDecisionDefinitionQuery(
      final @Nullable DecisionDefinitionSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.decisionDefinitionSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromDecisionDefinitionSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::decisionDefinition,
            SearchQuerySortRequestMapper::applyDecisionDefinitionSortField);
    final var filter = SearchQueryFilterMapper.toDecisionDefinitionFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::decisionDefinitionSearchQuery);
  }

  public static Either<ProblemDetail, DecisionRequirementsQuery> toDecisionRequirementsQuery(
      final @Nullable DecisionRequirementsSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.decisionRequirementsSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromDecisionRequirementsSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::decisionRequirements,
            SearchQuerySortRequestMapper::applyDecisionRequirementsSortField);
    final var filter = SearchQueryFilterMapper.toDecisionRequirementsFilter(request.getFilter());
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::decisionRequirementsSearchQuery);
  }

  public static Either<ProblemDetail, FlowNodeInstanceQuery> toElementInstanceQuery(
      final io.camunda.gateway.protocol.model.simple.@Nullable ElementInstanceSearchQuery query) {
    return toElementInstanceQuery(
        query == null
            ? null
            : ElementInstanceSearchQuery.Builder.create()
                .filter(SimpleSearchQueryMapper.toElementInstanceFilter(query.getFilter()))
                .page(SimpleSearchQueryMapper.toPageRequest(query.getPage()))
                .sort(query.getSort() == null ? List.of() : query.getSort())
                .build());
  }

  public static Either<ProblemDetail, FlowNodeInstanceQuery> toElementInstanceQuery(
      final @Nullable ElementInstanceSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.flownodeInstanceSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromElementInstanceSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::flowNodeInstance,
            SearchQuerySortRequestMapper::applyElementInstanceSortField);
    final var filter = SearchQueryFilterMapper.toElementInstanceFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::flownodeInstanceSearchQuery);
  }

  public static Either<ProblemDetail, DecisionInstanceQuery> toDecisionInstanceQuery(
      final @Nullable DecisionInstanceSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.decisionInstanceSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromDecisionInstanceSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::decisionInstance,
            SearchQuerySortRequestMapper::applyDecisionInstanceSortField);
    final var filter = SearchQueryFilterMapper.toDecisionInstanceFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::decisionInstanceSearchQuery);
  }

  public static Either<ProblemDetail, UserTaskQuery> toUserTaskQuery(
      final io.camunda.gateway.protocol.model.simple.@Nullable UserTaskSearchQuery query) {
    return toUserTaskQuery(
        query == null
            ? null
            : UserTaskSearchQuery.Builder.create()
                .filter(SimpleSearchQueryMapper.toUserTaskFilter(query.getFilter()))
                .page(SimpleSearchQueryMapper.toPageRequest(query.getPage()))
                .sort(query.getSort() == null ? List.of() : query.getSort())
                .includeVariables(query.getIncludeVariables())
                .build());
  }

  public static Either<ProblemDetail, UserTaskQuery> toUserTaskQuery(
      final @Nullable UserTaskSearchQuery request) {

    if (request == null) {
      return Either.right(SearchQueryBuilders.userTaskSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromUserTaskSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::userTask,
            SearchQuerySortRequestMapper::applyUserTaskSortField);
    final var filter = SearchQueryFilterMapper.toUserTaskFilter(request.getFilter());
    final List<String> includeVariables =
        Objects.requireNonNullElse(request.getIncludeVariables(), List.of());
    return buildSearchQuery(
        filter,
        sort,
        page,
        validateIncludeVariables(includeVariables, request.getPage()),
        () -> SearchQueryBuilders.userTaskSearchQuery().includeVariables(includeVariables));
  }

  /**
   * Caps the cost of a search that returns variables: each requested name is looked up on the
   * scopes of every user task of the page. An empty list reads no variables, so it is not limited.
   */
  private static List<String> validateIncludeVariables(
      final List<String> includeVariables, final @Nullable SearchQueryPageRequest page) {
    if (includeVariables.isEmpty()) {
      return List.of();
    }
    final List<String> violations = new ArrayList<>();
    if (includeVariables.stream().anyMatch(Objects::isNull)) {
      violations.add(ERROR_MESSAGE_NULL_INCLUDE_VARIABLE);
    }
    if (includeVariables.size() > MAX_INCLUDE_VARIABLES) {
      violations.add(
          ERROR_MESSAGE_TOO_MANY_INCLUDE_VARIABLES.formatted(
              includeVariables.size(), MAX_INCLUDE_VARIABLES));
    }
    Optional.ofNullable(page)
        .flatMap(SearchQueryRequestMapper::getPageLimit)
        .filter(limit -> limit > MAX_PAGE_LIMIT_WITH_INCLUDE_VARIABLES)
        .ifPresent(
            limit ->
                violations.add(
                    ERROR_MESSAGE_PAGE_LIMIT_TOO_HIGH_WITH_INCLUDE_VARIABLES.formatted(
                        limit, MAX_PAGE_LIMIT_WITH_INCLUDE_VARIABLES)));
    return violations;
  }

  public static Either<ProblemDetail, VariableQuery> toUserTaskVariableQuery(
      final io.camunda.gateway.protocol.model.simple.UserTaskVariableFilter filter,
      final io.camunda.gateway.protocol.model.simple.SearchQueryPageRequest page,
      final List<UserTaskVariableSearchQuerySortRequest> sort) {
    return toUserTaskVariableQuery(
        UserTaskVariableSearchQueryRequest.Builder.create()
            .filter(SimpleSearchQueryMapper.toUserTaskVariableFilter(filter))
            .page(SimpleSearchQueryMapper.toPageRequest(page))
            .sort(sort == null ? List.of() : sort)
            .build());
  }

  public static Either<ProblemDetail, VariableQuery> toUserTaskVariableQuery(
      final @Nullable UserTaskVariableSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.variableSearchQuery().build());
    }

    final var filter = SearchQueryFilterMapper.toUserTaskVariableFilter(request.getFilter());
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromUserTaskVariableSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::variable,
            SearchQuerySortRequestMapper::applyUserTaskVariableSortField);

    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::variableSearchQuery);
  }

  public static Either<ProblemDetail, VariableQuery> toUserTaskEffectiveVariableQuery(
      final io.camunda.gateway.protocol.model.simple.UserTaskVariableFilter filter,
      final io.camunda.gateway.protocol.model.simple.OffsetPagination page,
      final List<UserTaskVariableSearchQuerySortRequest> sort) {
    return toUserTaskEffectiveVariableQuery(
        UserTaskEffectiveVariableSearchQueryRequest.Builder.create()
            .filter(SimpleSearchQueryMapper.toUserTaskVariableFilter(filter))
            .page(SimpleSearchQueryMapper.toOffsetPagination(page))
            .sort(sort == null ? List.of() : sort)
            .build());
  }

  public static Either<ProblemDetail, VariableQuery> toUserTaskEffectiveVariableQuery(
      final @Nullable UserTaskEffectiveVariableSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.variableSearchQuery().build());
    }

    final var filter = SearchQueryFilterMapper.toUserTaskVariableFilter(request.getFilter());
    final var page = toOffsetPagination(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromUserTaskVariableSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::variable,
            SearchQuerySortRequestMapper::applyUserTaskVariableSortField);

    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::variableSearchQuery);
  }

  public static Either<ProblemDetail, VariableQuery> toElementInstanceEffectiveVariableQuery(
      final io.camunda.gateway.protocol.model.simple.ElementInstanceVariableFilter filter,
      final io.camunda.gateway.protocol.model.simple.OffsetPagination page,
      final List<VariableSearchQuerySortRequest> sort) {
    return toElementInstanceEffectiveVariableQuery(
        ElementInstanceEffectiveVariableSearchQueryRequest.Builder.create()
            .filter(SimpleSearchQueryMapper.toElementInstanceVariableFilter(filter))
            .page(SimpleSearchQueryMapper.toOffsetPagination(page))
            .sort(sort == null ? List.of() : sort)
            .build());
  }

  public static Either<ProblemDetail, VariableQuery> toElementInstanceEffectiveVariableQuery(
      final @Nullable ElementInstanceEffectiveVariableSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.variableSearchQuery().build());
    }

    final var filter = SearchQueryFilterMapper.toElementInstanceVariableFilter(request.getFilter());
    final var page = toOffsetPagination(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromVariableSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::variable,
            SearchQuerySortRequestMapper::applyVariableSortField);

    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::variableSearchQuery);
  }

  public static Either<ProblemDetail, VariableQuery> toVariableQuery(
      final io.camunda.gateway.protocol.model.simple.VariableFilter filter,
      final io.camunda.gateway.protocol.model.simple.SearchQueryPageRequest page,
      final List<VariableSearchQuerySortRequest> sort) {
    return toVariableQuery(
        VariableSearchQuery.Builder.create()
            .filter(SimpleSearchQueryMapper.toVariableFilter(filter))
            .page(SimpleSearchQueryMapper.toPageRequest(page))
            .sort(sort == null ? List.of() : sort)
            .build());
  }

  public static Either<ProblemDetail, VariableQuery> toVariableQuery(
      final @Nullable VariableSearchQuery request) {

    if (request == null) {
      return Either.right(SearchQueryBuilders.variableSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromVariableSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::variable,
            SearchQuerySortRequestMapper::applyVariableSortField);
    final var filter = SearchQueryFilterMapper.toVariableFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::variableSearchQuery);
  }

  public static Either<ProblemDetail, VariableNameQuery> toVariableNameQuery(
      final long processDefinitionKey,
      final @Nullable ProcessDefinitionVariableNameSearchQuery request) {
    if (request == null) {
      return Either.right(
          SearchQueryBuilders.variableNameSearchQuery()
              .filter(FilterBuilders.variable().processDefinitionKeys(processDefinitionKey).build())
              .build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var filter =
        SearchQueryFilterMapper.toVariableNameFilter(processDefinitionKey, request.getFilter());
    return buildSearchQuery(
        filter, Either.right(null), page, SearchQueryBuilders::variableNameSearchQuery);
  }

  public static Either<ProblemDetail, ClusterVariableQuery> toClusterVariableQuery(
      final @Nullable ClusterVariableSearchQueryRequest request) {

    if (request == null) {
      return Either.right(SearchQueryBuilders.clusterVariableSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromClusterVariableSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::clusterVariable,
            SearchQuerySortRequestMapper::applyClusterVariableSortField);
    final Either<List<String>, ClusterVariableFilter> filter =
        SearchQueryFilterMapper.toClusterVariableFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::clusterVariableSearchQuery);
  }

  public static Either<ProblemDetail, UserQuery> toUserQuery(final UserSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.userSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromUserSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::user,
            SearchQuerySortRequestMapper::applyUserSortField);
    final var filter = SearchQueryFilterMapper.toUserFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::userSearchQuery);
  }

  public static Either<ProblemDetail, IncidentQuery> toIncidentQuery(
      final io.camunda.gateway.protocol.model.simple.@Nullable IncidentSearchQuery query) {
    return toIncidentQuery(
        query == null
            ? null
            : IncidentSearchQuery.Builder.create()
                .filter(SimpleSearchQueryMapper.toIncidentFilter(query.getFilter()))
                .page(SimpleSearchQueryMapper.toPageRequest(query.getPage()))
                .sort(query.getSort() == null ? List.of() : query.getSort())
                .build());
  }

  public static Either<ProblemDetail, IncidentQuery> toIncidentQuery(
      final @Nullable IncidentSearchQuery request) {

    if (request == null) {
      return Either.right(SearchQueryBuilders.incidentSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromIncidentSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::incident,
            SearchQuerySortRequestMapper::applyIncidentSortField);
    final var filter = toIncidentFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::incidentSearchQuery);
  }

  public static Either<ProblemDetail, BatchOperationQuery> toBatchOperationQuery(
      final @Nullable BatchOperationSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.batchOperationQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromBatchOperationSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::batchOperation,
            SearchQuerySortRequestMapper::applyBatchOperationSortField);
    final var filter = SearchQueryFilterMapper.toBatchOperationFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::batchOperationQuery);
  }

  public static Either<ProblemDetail, BatchOperationItemQuery> toBatchOperationItemQuery(
      final @Nullable BatchOperationItemSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.batchOperationItemQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromBatchOperationItemSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::batchOperationItem,
            SearchQuerySortRequestMapper::applyBatchOperationItemSortField);
    final var filter = SearchQueryFilterMapper.toBatchOperationItemFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::batchOperationItemQuery);
  }

  public static Either<ProblemDetail, AuthorizationQuery> toAuthorizationQuery(
      final @Nullable AuthorizationSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.authorizationSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromAuthorizationSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::authorization,
            SearchQuerySortRequestMapper::applyAuthorizationSortField);
    final var filter = SearchQueryFilterMapper.toAuthorizationFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::authorizationSearchQuery);
  }

  public static Either<ProblemDetail, AuditLogQuery> toAuditLogQuery(
      final @Nullable AuditLogSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.auditLogSearchQuery().build());
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromAuditLogSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::auditLog,
            SearchQuerySortRequestMapper::applyAuditLogSortField);
    final var filter = SearchQueryFilterMapper.toAuditLogFilter(request.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::auditLogSearchQuery);
  }

  public static Either<ProblemDetail, VariableHistoryItemQuery> toVariableHistoryItemQuery(
      final @Nullable VariableHistoryItemSearchQuery request, final boolean truncateValues) {
    if (request == null) {
      return Either.right(
          SearchQueryBuilders.variableHistoryItemSearchQuery(
              q -> q.resultConfig(r -> r.includeFullValue(!truncateValues))));
    }

    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromVariableHistoryItemSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::variableHistoryItem,
            SearchQuerySortRequestMapper::applyVariableHistoryItemSortField);
    final var filter = SearchQueryFilterMapper.toVariableHistoryItemFilter(request.getFilter());
    return buildSearchQuery(
        filter,
        sort,
        page,
        () ->
            SearchQueryBuilders.variableHistoryItemSearchQuery()
                .resultConfig(r -> r.includeFullValue(!truncateValues)));
  }

  public static Either<ProblemDetail, AuditLogQuery> toUserTaskAuditLogQuery(
      final @Nullable UserTaskAuditLogSearchQueryRequest request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.auditLogSearchQuery().build());
    }

    final var filter = SearchQueryFilterMapper.toUserTaskAuditLogFilter(request.getFilter());
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromUserTaskAuditLogSearchRequest(request.getSort()),
            SortOptionBuilders::auditLog,
            SearchQuerySortRequestMapper::applyAuditLogSortField);

    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::auditLogSearchQuery);
  }

  public static Either<ProblemDetail, MessageSubscriptionQuery> toMessageSubscriptionQuery(
      final @Nullable MessageSubscriptionSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.messageSubscriptionSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromMessageSubscriptionSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::messageSubscription,
            SearchQuerySortRequestMapper::applyMessageSubscriptionSortField);
    final var filter = SearchQueryFilterMapper.toMessageSubscriptionFilter(request.getFilter());
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::messageSubscriptionSearchQuery);
  }

  public static Either<
          ProblemDetail,
          io.camunda.search.query.ProcessDefinitionMessageSubscriptionStatisticsQuery>
      toProcessDefinitionMessageSubscriptionStatisticsQuery(
          final @Nullable ProcessDefinitionMessageSubscriptionStatisticsQuery request) {
    if (request == null) {
      return Either.right(
          SearchQueryBuilders.processDefinitionMessageSubscriptionStatisticsQuery().build());
    }
    final Either<List<String>, SearchQueryPage> page = toSearchQueryPage(request.getPage());
    final var filter = SearchQueryFilterMapper.toMessageSubscriptionFilter(request.getFilter());
    return buildSearchQuery(
        filter,
        Either.right(null),
        page,
        SearchQueryBuilders::processDefinitionMessageSubscriptionStatisticsQuery);
  }

  public static Either<ProblemDetail, CorrelatedMessageSubscriptionQuery>
      toCorrelatedMessageSubscriptionQuery(final CorrelatedMessageSubscriptionSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.correlatedMessageSubscriptionSearchQuery().build());
    }
    final var page = toSearchQueryPage(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromCorrelatedMessageSubscriptionSearchQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::correlatedMessageSubscription,
            SearchQuerySortRequestMapper::applyCorrelatedMessageSubscriptionSortField);
    final var filter =
        SearchQueryFilterMapper.toCorrelatedMessageSubscriptionFilter(request.getFilter());
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::correlatedMessageSubscriptionSearchQuery);
  }

  public static Either<
          ProblemDetail, io.camunda.search.query.ProcessDefinitionInstanceStatisticsQuery>
      toProcessDefinitionInstanceStatisticsQuery(
          final @Nullable ProcessDefinitionInstanceStatisticsQuery request) {
    final var filter =
        FilterBuilders.processInstance().states(ProcessInstanceState.ACTIVE.name()).build();
    if (request == null) {
      return Either.right(
          SearchQueryBuilders.processDefinitionInstanceStatisticsQuery().filter(filter).build());
    }

    final var page = toOffsetPagination(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromProcessDefinitionInstanceStatisticsQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::processDefinitionInstanceStatistics,
            SearchQuerySortRequestMapper::applyProcessDefinitionInstanceStatisticsSortField);
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::processDefinitionInstanceStatisticsQuery);
  }

  public static Either<
          ProblemDetail, io.camunda.search.query.ProcessDefinitionInstanceVersionStatisticsQuery>
      toProcessDefinitionInstanceVersionStatisticsQuery(
          final @Nullable ProcessDefinitionInstanceVersionStatisticsQuery request) {
    if (request == null || request.getFilter() == null) {
      final var problem =
          RequestValidator.createProblemDetail(
              List.of(ERROR_MESSAGE_EMPTY_ATTRIBUTE.formatted("filter")));
      return Either.left(
          problem.orElseThrow(
              () ->
                  new IllegalStateException(
                      "Expected a validation problem for an empty filter but none was produced.")));
    }

    final var page = toOffsetPagination(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper
                .fromProcessDefinitionInstanceVersionStatisticsQuerySortRequest(request.getSort()),
            SortOptionBuilders::processDefinitionInstanceVersionStatistics,
            SearchQuerySortRequestMapper::applyProcessDefinitionInstanceVersionStatisticsSortField);
    final var filter = toProcessDefinitionInstanceVersionStatisticsFilter(request.getFilter());
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::processDefinitionInstanceVersionStatisticsQuery);
  }

  public static Either<
          ProblemDetail, io.camunda.search.query.IncidentProcessInstanceStatisticsByErrorQuery>
      toIncidentProcessInstanceStatisticsByErrorQuery(
          final @Nullable IncidentProcessInstanceStatisticsByErrorQuery request) {
    if (request == null) {
      return Either.right(
          SearchQueryBuilders.incidentProcessInstanceStatisticsByErrorQuery().build());
    }

    final var page = toOffsetPagination(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper
                .fromIncidentProcessInstanceStatisticsByErrorQuerySortRequest(request.getSort()),
            SortOptionBuilders::incidentProcessInstanceStatisticsByError,
            SearchQuerySortRequestMapper::applyIncidentProcessInstanceStatisticsByErrorSortField);
    final var filter = FilterBuilders.incident().build();
    return buildSearchQuery(
        filter, sort, page, SearchQueryBuilders::incidentProcessInstanceStatisticsByErrorQuery);
  }

  public static Either<
          ProblemDetail, io.camunda.search.query.IncidentProcessInstanceStatisticsByDefinitionQuery>
      toIncidentProcessInstanceStatisticsByDefinitionQuery(
          final IncidentProcessInstanceStatisticsByDefinitionQuery request) {
    final var page = toOffsetPagination(request.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper
                .fromIncidentProcessInstanceStatisticsByDefinitionQuerySortRequest(
                    request.getSort()),
            SortOptionBuilders::incidentProcessInstanceStatisticsByDefinition,
            SearchQuerySortRequestMapper
                ::applyIncidentProcessInstanceStatisticsByDefinitionSortField);

    final var filter =
        SearchQueryFilterMapper.toIncidentProcessInstanceStatisticsByDefinitionFilter(
            request.getFilter());
    return buildSearchQuery(
        filter,
        sort,
        page,
        SearchQueryBuilders::incidentProcessInstanceStatisticsByDefinitionQuery);
  }

  public static Either<ProblemDetail, GlobalListenerQuery> toGlobalTaskListenerQuery(
      final @Nullable GlobalTaskListenerSearchQueryRequest request) {
    // Create empty request if not provided, then pass through normal transformation to apply
    // default values
    final GlobalTaskListenerSearchQueryRequest actualRequest =
        request == null ? GlobalTaskListenerSearchQueryRequest.Builder.create().build() : request;

    final var page = SearchQueryRequestMapper.toSearchQueryPage(actualRequest.getPage());
    final var sort =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromGlobalTaskListenerSearchQuerySortRequest(
                actualRequest.getSort()),
            SortOptionBuilders::globalListener,
            SearchQuerySortRequestMapper::applyGlobalTaskListenerSortField);
    final var filter =
        SearchQueryFilterMapper.toGlobalTaskListenerFilter(actualRequest.getFilter());
    return buildSearchQuery(filter, sort, page, SearchQueryBuilders::globalListenerSearchQuery);
  }

  private static Either<List<String>, SearchQueryPage> toSearchQueryPage(
      final @Nullable SearchQueryPageRequest requestedPage) {
    if (requestedPage == null) {
      return Either.right(null);
    }

    final List<String> violations = new ArrayList<>();
    validatePageAttributes(requestedPage, violations);

    if (!violations.isEmpty()) {
      return Either.left(violations);
    }

    return switch (requestedPage) {
      case final CursorBackwardPagination req -> Either.right(innerToSearchQueryPage(req));
      case final CursorForwardPagination req -> Either.right(innerToSearchQueryPage(req));
      case final OffsetPagination req -> Either.right(innerToSearchQueryPage(req));
      case final LimitPagination req -> Either.right(innerToSearchQueryPage(req));
      default -> Either.left(List.of(ERROR_SEARCH_UNKNOWN_PAGE_TYPE));
    };
  }

  private static void validatePageAttributes(
      final SearchQueryPageRequest requestedPage, final List<String> violations) {
    getPageLimit(requestedPage)
        .filter(limit -> limit < 0)
        .ifPresent(
            limit ->
                violations.add(
                    ERROR_MESSAGE_INVALID_ATTRIBUTE_VALUE.formatted(
                        "page.limit", limit, "a non-negative number")));

    if (requestedPage instanceof final OffsetPagination req) {
      final Integer from = req.getFrom();
      if (from != null && from < 0) {
        violations.add(
            ERROR_MESSAGE_INVALID_ATTRIBUTE_VALUE.formatted(
                "page.from", from, "a non-negative number"));
      }
    }
  }

  private static Optional<Integer> getPageLimit(final SearchQueryPageRequest requestedPage) {
    return Optional.ofNullable(
        switch (requestedPage) {
          case final CursorBackwardPagination req -> req.getLimit();
          case final CursorForwardPagination req -> req.getLimit();
          case final OffsetPagination req -> req.getLimit();
          case final LimitPagination req -> req.getLimit();
          default -> null;
        });
  }

  private static SearchQueryPage innerToSearchQueryPage(
      final CursorBackwardPagination requestedPage) {
    return SearchQueryPage.of(
        (p) -> p.size(requestedPage.getLimit()).before(requestedPage.getBefore()));
  }

  private static SearchQueryPage innerToSearchQueryPage(
      final CursorForwardPagination requestedPage) {
    return SearchQueryPage.of(
        (p) -> p.size(requestedPage.getLimit()).after(requestedPage.getAfter()));
  }

  private static SearchQueryPage innerToSearchQueryPage(final OffsetPagination requestedPage) {
    return SearchQueryPage.of(
        (p) -> p.size(requestedPage.getLimit()).from(requestedPage.getFrom()));
  }

  private static SearchQueryPage innerToSearchQueryPage(final LimitPagination requestedPage) {
    return SearchQueryPage.of((p) -> p.size(requestedPage.getLimit()));
  }

  private static Either<ProblemDetail, Void> validateProcessDefinitionIsLatestVersionConstraints(
      final ProcessDefinitionSearchQuery request) {
    final List<String> violations = new ArrayList<>();

    // Check if isLatestVersion filter is set to true
    final var filter = request.getFilter();
    if (filter == null || filter.getIsLatestVersion() == null || !filter.getIsLatestVersion()) {
      return Either.right(null);
    }

    // Validate pagination: only 'after' and 'limit' are allowed
    final var page = request.getPage();
    if (page != null) {
      if (page instanceof CursorBackwardPagination) {
        violations.add(
            ERROR_MESSAGE_UNSUPPORTED_PAGINATION_WITH_IS_LATEST_VERSION.formatted("before"));
      } else if (page instanceof OffsetPagination) {
        violations.add(
            ERROR_MESSAGE_UNSUPPORTED_PAGINATION_WITH_IS_LATEST_VERSION.formatted("from"));
      }
    }

    // Validate sorting: only 'processDefinitionId' and 'tenantId' are allowed
    final var sort = request.getSort();
    if (sort != null && !sort.isEmpty()) {
      for (final var sortRequest : sort) {
        final var field = sortRequest.getField();
        if (field != null
            && field
                != io.camunda.gateway.protocol.model.ProcessDefinitionSearchQuerySortRequest
                    .FieldEnum.PROCESS_DEFINITION_ID
            && field
                != io.camunda.gateway.protocol.model.ProcessDefinitionSearchQuerySortRequest
                    .FieldEnum.TENANT_ID) {
          violations.add(
              ERROR_MESSAGE_UNSUPPORTED_SORT_FIELD_WITH_IS_LATEST_VERSION.formatted(field));
        }
      }
    }

    if (!violations.isEmpty()) {
      final var problem = RequestValidator.createProblemDetail(violations);
      if (problem.isPresent()) {
        return Either.left(problem.get());
      }
    }

    return Either.right(null);
  }

  private static Either<List<String>, SearchQueryPage> toOffsetPagination(
      final @Nullable OffsetPagination requestedPage) {

    if (requestedPage == null) {
      return Either.right(null);
    }

    final List<String> violations = new ArrayList<>();
    validatePageAttributes(requestedPage, violations);

    if (!violations.isEmpty()) {
      return Either.left(violations);
    }

    // Delegate to the existing mapping
    return Either.right(innerToSearchQueryPage(requestedPage));
  }

  private static <
          T,
          B extends TypedSearchQueryBuilder<T, B, F, S>,
          F extends FilterBase,
          S extends SortOption>
      Either<ProblemDetail, T> buildSearchQuery(
          final F filter,
          final Either<List<String>, S> sorting,
          final Either<List<String>, SearchQueryPage> page,
          final Supplier<B> queryBuilderSupplier) {
    return buildSearchQuery(Either.right(filter), sorting, page, queryBuilderSupplier);
  }

  private static <
          T,
          B extends TypedSearchQueryBuilder<T, B, F, S>,
          F extends FilterBase,
          S extends SortOption>
      Either<ProblemDetail, T> buildSearchQuery(
          final Either<List<String>, F> filter,
          final Either<List<String>, S> sorting,
          final Either<List<String>, SearchQueryPage> page,
          final Supplier<B> queryBuilderSupplier) {
    return buildSearchQuery(filter, sorting, page, List.of(), queryBuilderSupplier);
  }

  private static <
          T,
          B extends TypedSearchQueryBuilder<T, B, F, S>,
          F extends FilterBase,
          S extends SortOption>
      Either<ProblemDetail, T> buildSearchQuery(
          final Either<List<String>, F> filter,
          final Either<List<String>, S> sorting,
          final Either<List<String>, SearchQueryPage> page,
          final List<String> otherViolations,
          final Supplier<B> queryBuilderSupplier) {
    final List<String> validationErrors = new ArrayList<>();
    if (filter.isLeft()) {
      validationErrors.addAll(filter.getLeft());
    }
    if (sorting.isLeft()) {
      validationErrors.addAll(sorting.getLeft());
    }
    if (page.isLeft()) {
      validationErrors.addAll(page.getLeft());
    }
    validationErrors.addAll(otherViolations);

    return getResult(
        RequestValidator.createProblemDetail(validationErrors),
        () ->
            queryBuilderSupplier
                .get()
                .page(page.get())
                .filter(filter.get())
                .sort(sorting.get())
                .build());
  }

  public static Either<ProblemDetail, DeployedResourceQuery> toDeployedResourceQuery(
      final ResourceSearchQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.deployedResourceSearchQuery().build());
    }

    final var filterResult = SearchQueryFilterMapper.toDeployedResourceFilter(request.getFilter());
    final var sortResult =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromResourceSearchQuerySortRequest(request.getSort()),
            SortOptionBuilders::deployedResource,
            SearchQuerySortRequestMapper::applyResourceSortField);
    final var pageResult = toSearchQueryPage(request.getPage());

    return buildSearchQuery(
        filterResult, sortResult, pageResult, SearchQueryBuilders::deployedResourceSearchQuery);
  }

  public static Either<ProblemDetail, ElementInstanceWaitStateQuery>
      toElementInstanceWaitStateQuery(
          final io.camunda.gateway.protocol.model.simple.@Nullable ElementInstanceWaitStateQuery
              query) {
    return toElementInstanceWaitStateQuery(
        query == null
            ? null
            : io.camunda.gateway.protocol.model.ElementInstanceWaitStateQuery.Builder.create()
                .filter(SimpleSearchQueryMapper.toElementInstanceWaitStateFilter(query.getFilter()))
                .page(SimpleSearchQueryMapper.toPageRequest(query.getPage()))
                .sort(query.getSort() == null ? List.of() : query.getSort())
                .build());
  }

  public static Either<ProblemDetail, ElementInstanceWaitStateQuery>
      toElementInstanceWaitStateQuery(
          final io.camunda.gateway.protocol.model.@Nullable ElementInstanceWaitStateQuery request) {
    if (request == null) {
      return Either.right(SearchQueryBuilders.elementInstanceWaitStateSearchQuery().build());
    }

    final var filterResult =
        SearchQueryFilterMapper.toElementInstanceWaitStateFilter(request.getFilter());
    final var sortResult =
        SearchQuerySortRequestMapper.toSearchQuerySort(
            SearchQuerySortRequestMapper.fromElementInstanceWaitStateQuerySortRequest(
                request.getSort()),
            SortOptionBuilders::waitState,
            SearchQuerySortRequestMapper::applyWaitStateSortField);
    final var pageResult = toSearchQueryPage(request.getPage());

    return buildSearchQuery(
        filterResult,
        sortResult,
        pageResult,
        SearchQueryBuilders::elementInstanceWaitStateSearchQuery);
  }
}
