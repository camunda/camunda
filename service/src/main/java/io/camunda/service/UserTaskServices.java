/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static io.camunda.search.query.SearchQueryBuilders.auditLogSearchQuery;
import static io.camunda.search.query.SearchQueryBuilders.flownodeInstanceSearchQuery;
import static io.camunda.search.query.SearchQueryBuilders.userTaskSearchQuery;
import static io.camunda.search.query.SearchQueryBuilders.variableSearchQuery;
import static io.camunda.service.authorization.Authorizations.PROCESS_DEFINITION_READ_USER_TASK_AUTHORIZATION;
import static io.camunda.service.authorization.Authorizations.USER_TASK_READ_AUTHORIZATION;
import static io.camunda.service.authorization.Authorizations.USER_TASK_READ_BY_PROPERTIES_AUTHORIZATION;

import io.camunda.search.clients.UserTaskSearchClient;
import io.camunda.search.entities.AuditLogEntity;
import io.camunda.search.entities.FormEntity;
import io.camunda.search.entities.UserTaskEntity;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.query.AuditLogQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.UserTaskQuery;
import io.camunda.search.query.UserTaskQuery.Builder;
import io.camunda.search.query.VariableQuery;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.core.auth.SecurityContext;
import io.camunda.security.core.auth.condition.AuthorizationCondition;
import io.camunda.security.core.auth.condition.AuthorizationConditions;
import io.camunda.service.cache.ProcessCache;
import io.camunda.service.cache.ProcessCacheItem;
import io.camunda.service.search.core.SearchQueryService;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.util.ObjectBuilder;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUserTaskAssignmentRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUserTaskCompletionRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUserTaskLookupRequest;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUserTaskUpdateRequest;
import io.camunda.zeebe.gateway.validation.VariableNameLimits;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskLookupRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

public final class UserTaskServices
    extends SearchQueryService<UserTaskServices, UserTaskQuery, UserTaskEntity> {

  private static final Predicate<UserTaskEntity> NEEDS_CACHE_ENRICHMENT =
      u -> !u.hasName() || !u.hasProcessName() || u.processDefinitionVersion() == null;

  private static final AuthorizationCondition USER_TASK_AUTHORIZATIONS =
      AuthorizationConditions.anyOf(
          PROCESS_DEFINITION_READ_USER_TASK_AUTHORIZATION.withResourceIdSupplier(
              UserTaskEntity::processDefinitionId),
          USER_TASK_READ_AUTHORIZATION.withResourceIdSupplier(
              ut -> String.valueOf(ut.userTaskKey())),
          USER_TASK_READ_BY_PROPERTIES_AUTHORIZATION);

  private final UserTaskSearchClient userTaskSearchClient;
  private final FormServices formServices;
  private final ElementInstanceServices elementInstanceServices;
  private final VariableServices variableServices;
  private final ProcessCache processCache;
  private final AuditLogServices auditLogServices;
  private final VariableNameLimits variableNameLimits;

  public UserTaskServices(
      final String physicalTenantId,
      final BrokerClient brokerClient,
      final SecurityContextProvider securityContextProvider,
      final UserTaskSearchClient userTaskSearchClient,
      final FormServices formServices,
      final ElementInstanceServices elementInstanceServices,
      final VariableServices variableServices,
      final AuditLogServices auditLogServices,
      final ProcessCache processCache,
      final ApiServicesExecutorProvider executorProvider,
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter) {
    this(
        physicalTenantId,
        brokerClient,
        securityContextProvider,
        userTaskSearchClient,
        formServices,
        elementInstanceServices,
        variableServices,
        auditLogServices,
        processCache,
        executorProvider,
        brokerRequestAuthorizationConverter,
        VariableNameLimits.DEFAULT);
  }

  public UserTaskServices(
      final String physicalTenantId,
      final BrokerClient brokerClient,
      final SecurityContextProvider securityContextProvider,
      final UserTaskSearchClient userTaskSearchClient,
      final FormServices formServices,
      final ElementInstanceServices elementInstanceServices,
      final VariableServices variableServices,
      final AuditLogServices auditLogServices,
      final ProcessCache processCache,
      final ApiServicesExecutorProvider executorProvider,
      final BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter,
      final VariableNameLimits variableNameLimits) {
    super(
        physicalTenantId,
        brokerClient,
        securityContextProvider,
        executorProvider,
        brokerRequestAuthorizationConverter);
    this.userTaskSearchClient = userTaskSearchClient;
    this.formServices = formServices;
    this.elementInstanceServices = elementInstanceServices;
    this.variableServices = variableServices;
    this.auditLogServices = auditLogServices;
    this.processCache = processCache;
    this.variableNameLimits = variableNameLimits;
  }

  @Override
  public SearchQueryResult<UserTaskEntity> search(
      final UserTaskQuery query, final CamundaAuthentication authentication) {
    return search(
        query,
        securityContextProvider.provideSecurityContext(authentication, USER_TASK_AUTHORIZATIONS));
  }

  private SearchQueryResult<UserTaskEntity> search(
      final UserTaskQuery query, final SecurityContext securityContext) {
    final var result =
        executeSearchRequest(
            () -> userTaskSearchClient.withSecurityContext(securityContext).searchUserTasks(query));

    return withEffectiveVariables(toCacheEnrichedResult(result), query.includeVariables());
  }

  /**
   * Resolves the effective value of the requested variables for every task of the page, with a
   * fixed number of store queries whatever the page size: the tree paths of the tasks' element
   * instances, then the variables with the requested names on any of those scopes. Per task, the
   * innermost scope wins, as in {@link #searchUserTaskEffectiveVariables}.
   *
   * <p>Only the tasks the search returned are read, so tenant and task authorizations already hold
   * and the two extra queries run unauthenticated, like the single-task variant. Only the stored
   * preview of each value is read, never the full value.
   */
  private SearchQueryResult<UserTaskEntity> withEffectiveVariables(
      final SearchQueryResult<UserTaskEntity> result, final List<String> names) {
    final List<UserTaskEntity> tasks = result.items();
    if (names.isEmpty() || tasks.isEmpty()) {
      return result;
    }

    // 1. Find each task's scopes. A task only knows its element instance; the scopes it can read
    // variables from (process instance, sub-processes, itself) are in the tree path of that element
    // instance. One query for all the tasks already fetched, not one per task.
    final var scopesByTask = scopesByUserTask(tasks);
    final var allScopes = scopesByTask.values().stream().flatMap(List::stream).distinct().toList();

    // 2. Read the variables of every task at once: the requested names on any of the scopes above,
    // preview only. The rows come back flat and do not say yet which task they belong to.
    final var variables =
        executeSearchRequest(
                () ->
                    variableServices.search(
                        variableSearchQuery(
                            q ->
                                q.filter(f -> f.scopeKeys(allScopes).names(names))
                                    .resultConfig(r -> r.includeFullValue(false))
                                    .unlimited()),
                        CamundaAuthentication.anonymous()))
            .items();

    // 3. Group the flat rows by scope, so a task can pick the ones on its own scopes.
    final var variablesByScope =
        variables.stream().collect(Collectors.groupingBy(VariableEntity::scopeKey));

    // 4. Build each task's answer: the variables on its own scopes, one per name with the innermost
    // scope winning (a task with "city" on its process instance and on itself gets its own). A name
    // that exists on none of the task's scopes is absent from its list.
    final var tasksWithVariables =
        tasks.stream()
            .map(
                task -> {
                  final var scopes = scopesByTask.get(task.userTaskKey());
                  final var inScope =
                      scopes.stream()
                          .flatMap(
                              scope -> variablesByScope.getOrDefault(scope, List.of()).stream())
                          .toList();
                  return task.withVariables(deduplicateVariablesByScope(inScope, scopes));
                })
            .toList();
    return result.withItems(tasksWithVariables);
  }

  /**
   * The scopes in which the variables of each task of the page live.
   *
   * <p>Each key of the map is the {@code userTaskKey} of a task of the page. Each value is the list
   * of scope keys of that task, ordered from the outermost to the innermost: the process instance
   * first, then any enclosing sub-process, and the task's own element instance last. For a task
   * with the tree path {@code 1/2/3} the value is {@code [1, 2, 3]}.
   *
   * <p>The order matters: {@link #deduplicateVariablesByScope} reads a scope's position in the list
   * as its depth, so the innermost scope wins when two scopes hold the same variable name.
   *
   * <p>Every task of the page has an entry. When its tree path is missing or unusable, the value is
   * {@code [processInstanceKey, elementInstanceKey]}.
   */
  private Map<Long, List<Long>> scopesByUserTask(final List<UserTaskEntity> tasks) {
    final var elementInstanceKeys =
        tasks.stream().map(UserTaskEntity::elementInstanceKey).distinct().toList();
    final var treePaths = new HashMap<Long, String>();
    executeSearchRequest(
            () ->
                elementInstanceServices.search(
                    flownodeInstanceSearchQuery(
                        q ->
                            q.filter(f -> f.flowNodeInstanceKeys(elementInstanceKeys)).unlimited()),
                    CamundaAuthentication.anonymous()))
        .items()
        .forEach(
            instance -> {
              if (instance.treePath() != null) {
                treePaths.put(instance.flowNodeInstanceKey(), instance.treePath());
              }
            });

    final var scopes = new HashMap<Long, List<Long>>();
    for (final var task : tasks) {
      scopes.put(
          task.userTaskKey(),
          parseScopes(treePaths.get(task.elementInstanceKey()))
              // the element instance is not exported yet, or its path is unusable: the task and
              // its process instance are the only scopes we can be sure of
              .orElseGet(() -> List.of(task.processInstanceKey(), task.elementInstanceKey())));
    }
    return scopes;
  }

  /**
   * The keys of a tree path such as {@code 1/2/3}, or empty when there is none or it is not made of
   * plain keys (a very deep path can be stored in the prefixed form, e.g. {@code PI_1/FNI_3}).
   * Falling back for that task keeps one unusable path from failing the whole page.
   */
  private static Optional<List<Long>> parseScopes(final @Nullable String treePath) {
    if (treePath == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(Arrays.stream(treePath.split("/")).map(Long::valueOf).toList());
    } catch (final NumberFormatException e) {
      return Optional.empty();
    }
  }

  private SearchQueryResult<UserTaskEntity> toCacheEnrichedResult(
      final SearchQueryResult<UserTaskEntity> result) {

    final var processDefinitionKeys =
        result.items().stream()
            .filter(NEEDS_CACHE_ENRICHMENT)
            .map(UserTaskEntity::processDefinitionKey)
            .collect(Collectors.toSet());

    if (processDefinitionKeys.isEmpty()) {
      return result;
    }

    final var cacheResult = processCache.getCacheItems(processDefinitionKeys);

    return result.withItems(
        result.items().stream()
            .map(
                item ->
                    toCacheEnrichedUserTaskEntity(
                        item, cacheResult.getProcessItem(item.processDefinitionKey())))
            .collect(Collectors.toList()));
  }

  private UserTaskEntity toCacheEnrichedUserTaskEntity(
      UserTaskEntity item, final ProcessCacheItem cachedItem) {

    if (!item.hasName()) {
      item = item.withName(cachedItem.getElementName(item.elementId()));
    }
    if (!item.hasProcessName()) {
      item = item.withProcessName(cachedItem.getProcessName());
    }
    if (item.processDefinitionVersion() == null) {
      item = item.withProcessDefinitionVersion(cachedItem.getProcessDefinitionVersion());
    }

    return item;
  }

  public SearchQueryResult<UserTaskEntity> search(
      final Function<Builder, ObjectBuilder<UserTaskQuery>> fn,
      final CamundaAuthentication authentication) {
    return search(userTaskSearchQuery(fn), authentication);
  }

  /**
   * The operation reference is stored on the broker command's record metadata. When a task listener
   * intercepts the operation, the engine persists the reference via {@code AsyncRequestBehavior}
   * and restores it from the stored async request when the listener completes or denies the
   * operation, so the final outcome events keep the original operation's reference.
   */
  public CompletableFuture<UserTaskRecord> assignUserTask(
      final long userTaskKey,
      final String assignee,
      final String action,
      final boolean allowOverride,
      final Long operationReference,
      final CamundaAuthentication authentication) {
    final var brokerRequest =
        new BrokerUserTaskAssignmentRequest(
            userTaskKey,
            assignee,
            action,
            allowOverride ? UserTaskIntent.ASSIGN : UserTaskIntent.CLAIM);
    if (operationReference != null) {
      brokerRequest.setOperationReference(operationReference);
    }
    return sendBrokerRequest(brokerRequest, authentication);
  }

  public CompletableFuture<UserTaskRecord> completeUserTask(
      final long userTaskKey,
      final Map<String, Object> variables,
      final String action,
      final Long operationReference,
      final CamundaAuthentication authentication) {
    final var brokerRequest =
        new BrokerUserTaskCompletionRequest(
            userTaskKey, getDocumentOrEmpty(variables), action, variableNameLimits);
    if (operationReference != null) {
      brokerRequest.setOperationReference(operationReference);
    }
    return sendBrokerRequest(brokerRequest, authentication);
  }

  public CompletableFuture<UserTaskRecord> unassignUserTask(
      final long userTaskKey,
      final String action,
      final Long operationReference,
      final CamundaAuthentication authentication) {
    final var brokerRequest =
        new BrokerUserTaskAssignmentRequest(userTaskKey, "", action, UserTaskIntent.ASSIGN);
    if (operationReference != null) {
      brokerRequest.setOperationReference(operationReference);
    }
    return sendBrokerRequest(brokerRequest, authentication);
  }

  public CompletableFuture<UserTaskRecord> updateUserTask(
      final long userTaskKey,
      final UserTaskRecord changeset,
      final String action,
      final Long operationReference,
      final CamundaAuthentication authentication) {
    final var brokerRequest = new BrokerUserTaskUpdateRequest(userTaskKey, changeset, action);
    if (operationReference != null) {
      brokerRequest.setOperationReference(operationReference);
    }
    return sendBrokerRequest(brokerRequest, authentication);
  }

  public CompletableFuture<UserTaskLookupRecord> lookupUserTask(
      final long userTaskKey,
      final List<String> fetchVariables,
      final CamundaAuthentication authentication) {
    return sendBrokerRequest(
        new BrokerUserTaskLookupRequest(userTaskKey, fetchVariables), authentication);
  }

  public UserTaskEntity getByKey(
      final long userTaskKey, final CamundaAuthentication authentication) {
    final var result =
        executeSearchRequest(
            () ->
                userTaskSearchClient
                    .withSecurityContext(
                        securityContextProvider.provideSecurityContext(
                            authentication, USER_TASK_AUTHORIZATIONS))
                    .getUserTask(userTaskKey));

    final var cachedItem = processCache.getCacheItem(result.processDefinitionKey());
    return toCacheEnrichedUserTaskEntity(result, cachedItem);
  }

  public Optional<FormEntity> getUserTaskForm(
      final long userTaskKey, final CamundaAuthentication authentication) {
    return Optional.ofNullable(getByKey(userTaskKey, authentication))
        .map(UserTaskEntity::formKey)
        .map(formKey -> formServices.getByKey(formKey, CamundaAuthentication.anonymous()));
  }

  public SearchQueryResult<VariableEntity> searchUserTaskVariables(
      final long userTaskKey,
      final VariableQuery variableQuery,
      final CamundaAuthentication authentication) {

    // Fetch the user task by key
    final var userTask = getByKey(userTaskKey, authentication);

    // Retrieve the tree path for the flow node instance associated to the user task
    final String treePath = fetchFlowNodeTreePath(userTask.elementInstanceKey());

    // Convert the tree path to a list of scope keys
    final List<Long> treePathList =
        treePath != null
            ? Arrays.stream(treePath.split("/")).map(Long::valueOf).toList()
            : Collections.emptyList();

    // Create a variable query with an additional filter for the scope keys
    final var variableQueryWithTreePathFilter =
        variableSearchQuery(
            q ->
                q.filter(f -> f.copyFrom(variableQuery.filter()).scopeKeys(treePathList))
                    .sort(variableQuery.sort())
                    .page(variableQuery.page()));

    // Execute the search
    return executeSearchRequest(
        () ->
            variableServices.search(
                variableQueryWithTreePathFilter, CamundaAuthentication.anonymous()));
  }

  public SearchQueryResult<VariableEntity> searchUserTaskEffectiveVariables(
      final long userTaskKey,
      final VariableQuery variableQuery,
      final CamundaAuthentication authentication) {

    final var userTask = getByKey(userTaskKey, authentication);

    final String treePath = fetchFlowNodeTreePath(userTask.elementInstanceKey());

    final List<Long> treePathList =
        treePath != null
            ? Arrays.stream(treePath.split("/")).map(Long::valueOf).toList()
            : Collections.emptyList();

    // Early exit: if there is no tree path or it only contains the user task itself,
    // there is no hierarchy and no deduplication is needed. Delegate to the standard
    // searchUserTaskVariables, but strip cursors since this endpoint does not support
    // cursor-based pagination (in the general case, we perform in-memory deduplication).
    if (treePathList.size() <= 1) {
      final var result = searchUserTaskVariables(userTaskKey, variableQuery, authentication);
      return new SearchQueryResult<>(
          result.total(), result.hasMoreTotalItems(), result.items(), null, null);
    }

    final var unlimitedQuery =
        variableSearchQuery(
            q ->
                q.filter(f -> f.copyFrom(variableQuery.filter()).scopeKeys(treePathList))
                    .sort(variableQuery.sort())
                    .unlimited());

    final var allVariables =
        executeSearchRequest(
            () -> variableServices.search(unlimitedQuery, CamundaAuthentication.anonymous()));

    // Deduplicate variables by name, keeping the one from the innermost scope.
    // Since this is a sorted result set by the user's criteria, we iterate through
    // it in order and use a LinkedHashMap to preserve that order while deduplicating.
    final List<VariableEntity> dedupedVariables =
        deduplicateVariablesByScope(allVariables.items(), treePathList);

    // Apply offset-based pagination to the deduplicated and sorted result.
    // Cursor-based pagination (after/before) is not supported for this endpoint because
    // deduplication and sorting are performed in-memory after fetching from the search backend.
    final var page = variableQuery.page();
    final int size = page.size() != null ? page.size() : SearchQueryPage.DEFAULT_SIZE;
    final int total = dedupedVariables.size();
    final int from = page.from() != null ? page.from() : 0;
    final int end = Math.min(from + size, total);
    final List<VariableEntity> pageItems =
        from < total ? new ArrayList<>(dedupedVariables.subList(from, end)) : List.of();

    return new SearchQueryResult<>(total, false, pageItems, null, null);
  }

  /**
   * Deduplicates variables by name, keeping the variable from the innermost scope (closest to the
   * user task). The variables list is already sorted according to the user's criteria. We iterate
   * through them in order, and for each variable name, we keep the one from the closest scope. If a
   * variable from a closer scope is encountered later, we replace the previous one and move it to
   * the end of the LinkedHashMap, preserving the relative order while ensuring innermost scope
   * wins.
   */
  private List<VariableEntity> deduplicateVariablesByScope(
      final List<VariableEntity> variables, final List<Long> treePathList) {

    // Create a map from scope key to its depth (distance from root).
    // Higher depth = closer to innermost (user task).
    final Map<Long, Integer> scopeDepth = new HashMap<>();
    for (int i = 0; i < treePathList.size(); i++) {
      scopeDepth.put(treePathList.get(i), i);
    }

    // Iterate through sorted variables and deduplicate by name,
    // keeping the one from the closest scope (highest depth).
    final var dedupedMap = new LinkedHashMap<String, VariableEntity>();

    for (final VariableEntity variable : variables) {
      final var currentDepth = scopeDepth.get(variable.scopeKey());
      final var existing = dedupedMap.get(variable.name());

      if (existing == null) {
        // First time seeing this variable name, add it
        dedupedMap.put(variable.name(), variable);
      } else {
        final var existingDepth = scopeDepth.get(existing.scopeKey());
        if (currentDepth > existingDepth) {
          // This variable is from a closer scope, replace the existing one and put it to the end of
          // the LinkedHashMap.
          dedupedMap.putLast(variable.name(), variable);
        }
        // else: existing variable is from a closer or equal scope, keep it
      }
    }

    return new ArrayList<>(dedupedMap.values());
  }

  public SearchQueryResult<AuditLogEntity> searchUserTaskAuditLogs(
      final long userTaskKey,
      final AuditLogQuery auditLogQuery,
      final CamundaAuthentication authentication) {
    getByKey(userTaskKey, authentication); // Ensure user task exists and is accessible

    // Create an audit log query with user task key filter
    final var auditLogWithUserTaskKeyFilter =
        auditLogSearchQuery(
            q ->
                q.filter(auditLogQuery.filter().toBuilder().userTaskKeys(userTaskKey).build())
                    .sort(auditLogQuery.sort())
                    .page(auditLogQuery.page()));

    // Execute the search
    return executeSearchRequest(
        () ->
            auditLogServices.search(
                auditLogWithUserTaskKeyFilter, CamundaAuthentication.anonymous()));
  }

  private String fetchFlowNodeTreePath(final long flowNodeInstanceKey) {
    return executeSearchRequest(
            () ->
                elementInstanceServices.getByKey(
                    flowNodeInstanceKey, CamundaAuthentication.anonymous()))
        .treePath();
  }
}
