/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static io.camunda.search.query.SearchQueryBuilders.auditLogSearchQuery;
import static io.camunda.search.query.SearchQueryBuilders.variableSearchQuery;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.instancio.Select.field;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.UserTaskSearchClient;
import io.camunda.search.entities.AuditLogEntity;
import io.camunda.search.entities.FlowNodeInstanceEntity;
import io.camunda.search.entities.FormEntity;
import io.camunda.search.entities.UserTaskEntity;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.exception.ResourceAccessDeniedException;
import io.camunda.search.filter.Operation;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.UserTaskQuery;
import io.camunda.search.query.VariableQuery;
import io.camunda.search.sort.SortOptionBuilders;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.service.authorization.Authorizations;
import io.camunda.service.cache.ProcessCache;
import io.camunda.service.cache.ProcessCacheItem;
import io.camunda.service.cache.ProcessCacheResult;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.gateway.api.util.StubbedBrokerClient;
import io.camunda.zeebe.gateway.impl.broker.request.BrokerUserTaskLookupRequest;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskLookupRecord;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.record.value.UserTaskLifecycleState;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.instancio.Instancio;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

public class UserTaskServiceTest {

  private static final String PHYSICAL_TENANT_ID = "test-tenant";
  private UserTaskServices services;
  private UserTaskSearchClient client;
  private FormServices formServices;
  private ElementInstanceServices elementInstanceServices;
  private VariableServices variableServices;
  private AuditLogServices auditLogServices;
  private ProcessCache processCache;
  private CamundaAuthentication authentication;

  @BeforeEach
  public void before() {
    client = mock(UserTaskSearchClient.class, RETURNS_SELF);
    formServices = mock(FormServices.class, RETURNS_SELF);
    elementInstanceServices = mock(ElementInstanceServices.class, RETURNS_SELF);
    variableServices = mock(VariableServices.class, RETURNS_SELF);
    auditLogServices = mock(AuditLogServices.class, RETURNS_SELF);
    processCache = mock(ProcessCache.class);
    authentication = mock(CamundaAuthentication.class);
    services =
        new UserTaskServices(
            PHYSICAL_TENANT_ID,
            mock(BrokerClient.class),
            mock(SecurityContextProvider.class),
            client,
            formServices,
            elementInstanceServices,
            variableServices,
            auditLogServices,
            processCache,
            mock(ApiServicesExecutorProvider.class),
            null);

    when(processCache.getCacheItems(any())).thenReturn(ProcessCacheResult.EMPTY);
  }

  @Nested
  class SearchUserTaskVariables {

    @Test
    public void searchVariablesShouldThrowExceptionWhenNotAuthorized() {
      // given
      when(client.getUserTask(any(Long.class)))
          .thenThrow(
              new ResourceAccessDeniedException(
                  Authorizations.PROCESS_DEFINITION_READ_USER_TASK_AUTHORIZATION));

      // when
      final ThrowingCallable executable =
          () -> services.searchUserTaskVariables(1L, variableSearchQuery().build(), authentication);

      // then
      final var exception =
          (ServiceException)
              assertThatThrownBy(executable).isInstanceOf(ServiceException.class).actual();
      assertThat(exception.getStatus()).isEqualTo(Status.FORBIDDEN);
      verify(client).getUserTask(any(Long.class));
      verify(elementInstanceServices, never()).search(any(), any());
      verify(variableServices, never()).search(any(), any());
    }

    @Test
    public void shouldReturnUserTaskVariables() {
      // given
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2/3")
              .create();
      final var variable =
          new VariableEntity(100L, "city", "Berlin", "Berlin", false, 3L, 1L, 1L, "proc", "t1");

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      when(variableServices.search(any(), any())).thenReturn(SearchQueryResult.of(variable));

      // when
      final SearchQueryResult<VariableEntity> searchQueryResult =
          services.searchUserTaskVariables(
              entity.userTaskKey(), variableSearchQuery().build(), authentication);

      // then
      assertThat(searchQueryResult.total()).isEqualTo(1);
      assertThat(searchQueryResult.items()).containsExactly(variable);
    }
  }

  @Nested
  class SearchUserTaskEffectiveVariables {

    @Test
    public void shouldDeduplicateVariablesByScope() {
      // given — same variable "city" at root scope (1) and inner scope (3)
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2/3")
              .create();
      final var outerVar =
          new VariableEntity(100L, "city", "Munich", "Munich", false, 1L, 1L, 1L, "proc", "t1");
      final var innerVar =
          new VariableEntity(101L, "city", "Berlin", "Berlin", false, 3L, 1L, 1L, "proc", "t1");

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(outerVar, innerVar));

      // when
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(
              entity.userTaskKey(), variableSearchQuery().build(), authentication);

      // then — innermost scope (3) wins, only one "city" returned
      assertThat(result.total()).isEqualTo(1);
      assertThat(result.items()).containsExactly(innerVar);
    }

    @Test
    public void shouldKeepInnermostScopeVariable() {
      // given — variable "x" at three scopes: root (1), middle (2), leaf (3)
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2/3")
              .create();
      final var rootVar =
          new VariableEntity(100L, "x", "root", "root", false, 1L, 1L, 1L, "proc", "t1");
      final var midVar =
          new VariableEntity(101L, "x", "mid", "mid", false, 2L, 1L, 1L, "proc", "t1");
      final var leafVar =
          new VariableEntity(102L, "x", "leaf", "leaf", false, 3L, 1L, 1L, "proc", "t1");

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(rootVar, midVar, leafVar));

      // when
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(
              entity.userTaskKey(), variableSearchQuery().build(), authentication);

      // then — leaf (innermost) wins
      assertThat(result.total()).isEqualTo(1);
      assertThat(result.items()).containsExactly(leafVar);
      assertThat(result.items().getFirst().value()).isEqualTo("leaf");
    }

    @Test
    public void shouldReturnCorrectTotalAfterDedup() {
      // given — 3 unique names across scopes, but 5 total variable documents
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2/3")
              .create();
      final var vars =
          List.of(
              new VariableEntity(1L, "a", "v1", "v1", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(2L, "a", "v2", "v2", false, 3L, 1L, 1L, "p", "t"),
              new VariableEntity(3L, "b", "v3", "v3", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(4L, "b", "v4", "v4", false, 2L, 1L, 1L, "p", "t"),
              new VariableEntity(5L, "c", "v5", "v5", false, 1L, 1L, 1L, "p", "t"));

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(b -> b.total(vars.size()).items(vars)));

      // when
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(
              entity.userTaskKey(), variableSearchQuery().build(), authentication);

      // then — 3 unique names after dedup, total reflects deduplicated count
      assertThat(result.total()).isEqualTo(3);
      assertThat(result.items()).hasSize(3);
      assertThat(result.items())
          .extracting(VariableEntity::name, VariableEntity::value)
          .containsExactlyInAnyOrder(tuple("a", "v2"), tuple("b", "v4"), tuple("c", "v5"));
    }

    @Test
    public void shouldSortDeduplicatedVariablesByNameAsc() {
      // given
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2")
              .create();
      final var vars =
          List.of(
              // apple only at scope 2
              new VariableEntity(3L, "apple", "a", "a", false, 2L, 1L, 1L, "p", "t"),
              // mango only at scope 1
              new VariableEntity(4L, "mango", "m", "m", false, 1L, 1L, 1L, "p", "t"),
              // zebra at scope 1 (outer) and scope 2 (inner) — inner wins after dedup
              new VariableEntity(1L, "zebra", "z-outer", "z-outer", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(2L, "zebra", "z-inner", "z-inner", false, 2L, 1L, 1L, "p", "t"));

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      // Mock returns variables sorted by name ASC (like data layer would)
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(b -> b.total(vars.size()).items(vars)));

      // when — sort by name ASC after deduplication
      final var query =
          VariableQuery.of(q -> q.sort(SortOptionBuilders.variable(s -> s.name().asc())));
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(entity.userTaskKey(), query, authentication);

      // then — 3 unique variables after dedup, sorted by name ASC
      assertThat(result.total()).isEqualTo(3);
      assertThat(result.items())
          .extracting(VariableEntity::name, VariableEntity::value)
          .containsExactly(tuple("apple", "a"), tuple("mango", "m"), tuple("zebra", "z-inner"));
    }

    @Test
    public void shouldSortDeduplicatedVariablesByValueDesc() {
      // given
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2")
              .create();
      final var vars =
          List.of(
              // Sorted by value DESC: zebra > charlie > bravo > alpha
              new VariableEntity(2L, "a", "zebra", "zebra", false, 2L, 1L, 1L, "p", "t"),
              new VariableEntity(3L, "b", "charlie", "charlie", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(4L, "c", "bravo", "bravo", false, 2L, 1L, 1L, "p", "t"),
              // Variable "a" at outer scope (comes after inner scope version in DESC sort)
              new VariableEntity(1L, "a", "alpha", "alpha", false, 1L, 1L, 1L, "p", "t"));

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      // Mock returns variables sorted by value DESC (like data layer would)
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(b -> b.total(vars.size()).items(vars)));

      // when — sort by value DESC after deduplication
      final var query =
          VariableQuery.of(q -> q.sort(SortOptionBuilders.variable(s -> s.value().desc())));
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(entity.userTaskKey(), query, authentication);

      // then — 3 unique variables, sorted by value DESC (zebra > charlie > bravo)
      assertThat(result.total()).isEqualTo(3);
      assertThat(result.items())
          .extracting(VariableEntity::name, VariableEntity::value)
          .containsExactly(tuple("a", "zebra"), tuple("b", "charlie"), tuple("c", "bravo"));
    }

    @Test
    public void shouldApplyPaginationAfterDedup() {
      // given — 6 variable documents across 2 scopes, 4 unique names after dedup
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2")
              .create();
      final var vars =
          List.of(
              // Sorted by name ASC: a, a, b, b, c, d
              new VariableEntity(1L, "a", "1-outer", "1-outer", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(2L, "a", "1-inner", "1-inner", false, 2L, 1L, 1L, "p", "t"),
              new VariableEntity(3L, "b", "2-outer", "2-outer", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(4L, "b", "2-inner", "2-inner", false, 2L, 1L, 1L, "p", "t"),
              new VariableEntity(5L, "c", "3", "3", false, 2L, 1L, 1L, "p", "t"),
              new VariableEntity(6L, "d", "4", "4", false, 2L, 1L, 1L, "p", "t"));

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      // Mock returns variables sorted by name ASC (like data layer would)
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(b -> b.total(vars.size()).items(vars)));

      // when — sort by name ASC, then paginate from=1, size=2
      final var query =
          VariableQuery.of(
              q ->
                  q.sort(SortOptionBuilders.variable(s -> s.name().asc()))
                      .page(p -> p.from(1).size(2)));
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(entity.userTaskKey(), query, authentication);

      // then — 4 unique after dedup, page returns items at index 1 and 2 (b-inner, c)
      assertThat(result.total()).isEqualTo(4);
      assertThat(result.items()).hasSize(2);
      assertThat(result.items())
          .extracting(VariableEntity::name, VariableEntity::value)
          .containsExactly(tuple("b", "2-inner"), tuple("c", "3"));
    }

    @Test
    public void shouldStripCursorsInEarlyExitCase() {
      // given — when treePathList.size() <= 1, the service takes an early exit and delegates
      // to searchUserTaskVariables. However, cursors must still be stripped because the
      // effective variables endpoint does not support cursor-based pagination.
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1") // Only 1 scope = early exit
              .create();
      final var vars =
          List.of(
              new VariableEntity(10L, "alpha", "a", "a", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(20L, "bravo", "b", "b", false, 1L, 1L, 1L, "p", "t"));

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      // The search backend returns cursors, but the early-exit must strip them
      when(variableServices.search(any(), any()))
          .thenReturn(new SearchQueryResult<>(2, false, vars, "start-cursor", "end-cursor"));

      // when
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(
              entity.userTaskKey(), variableSearchQuery().build(), authentication);

      // then — items are returned but cursors are stripped (null)
      assertThat(result.total()).isEqualTo(2);
      assertThat(result.items()).hasSize(2);
      assertThat(result.startCursor()).isNull();
      assertThat(result.endCursor()).isNull();
    }

    @Test
    public void shouldReturnNullCursors() {
      // given — cursors are not supported for this endpoint because deduplication and sorting
      // are performed in-memory.
      final var entity = Instancio.create(UserTaskEntity.class);
      final var flowNodeInstanceEntity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), entity.elementInstanceKey())
              .set(field(FlowNodeInstanceEntity::treePath), "1/2")
              .create();
      final var vars =
          List.of(
              new VariableEntity(10L, "alpha", "a", "a", false, 1L, 1L, 1L, "p", "t"),
              new VariableEntity(20L, "bravo", "b", "b", false, 2L, 1L, 1L, "p", "t"));

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(elementInstanceServices.getByKey(
              eq(flowNodeInstanceEntity.flowNodeInstanceKey()), any()))
          .thenReturn(flowNodeInstanceEntity);
      // The search backend returns cursors, but the service should strip them
      when(variableServices.search(any(), any()))
          .thenReturn(new SearchQueryResult<>(2, false, vars, "start-cursor", "end-cursor"));

      // when
      final SearchQueryResult<VariableEntity> result =
          services.searchUserTaskEffectiveVariables(
              entity.userTaskKey(), variableSearchQuery().build(), authentication);

      // then — items are returned but cursors are always null
      assertThat(result.total()).isEqualTo(2);
      assertThat(result.items()).hasSize(2);
      assertThat(result.startCursor()).isNull();
      assertThat(result.endCursor()).isNull();
    }
  }

  @Nested
  class SearchWithIncludedVariables {

    private UserTaskEntity task(
        final long userTaskKey, final long processInstanceKey, final long elementInstanceKey) {
      return Instancio.of(UserTaskEntity.class)
          .set(field(UserTaskEntity::userTaskKey), userTaskKey)
          .set(field(UserTaskEntity::processInstanceKey), processInstanceKey)
          .set(field(UserTaskEntity::elementInstanceKey), elementInstanceKey)
          .set(field(UserTaskEntity::variables), null)
          .create();
    }

    private FlowNodeInstanceEntity elementInstance(final long key, final String treePath) {
      return Instancio.of(FlowNodeInstanceEntity.class)
          .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), key)
          .set(field(FlowNodeInstanceEntity::treePath), treePath)
          .create();
    }

    private VariableEntity variable(final String name, final String value, final long scopeKey) {
      return new VariableEntity(
          scopeKey * 1000 + name.hashCode(), name, value, null, false, scopeKey, 1L, 1L, "p", "t");
    }

    private void givenTasks(final UserTaskEntity... tasks) {
      when(client.searchUserTasks(any())).thenReturn(SearchQueryResult.of(tasks));
    }

    private void givenElementInstances(final FlowNodeInstanceEntity... instances) {
      when(elementInstanceServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(instances));
    }

    private void givenVariables(final VariableEntity... variables) {
      when(variableServices.search(any(), any())).thenReturn(SearchQueryResult.of(variables));
    }

    private SearchQueryResult<UserTaskEntity> searchWithVariables(final String... names) {
      return services.search(
          UserTaskQuery.of(q -> q.includeVariables(List.of(names))), authentication);
    }

    @Test
    public void shouldNotReadVariablesWhenNoneAreRequested() {
      // given
      givenTasks(task(10L, 1L, 3L));

      // when
      final var result = searchWithVariables();

      // then the tasks are returned as before, without variables
      assertThat(result.items()).hasSize(1);
      assertThat(result.items().getFirst().variables()).isEmpty();
      verify(elementInstanceServices, never()).search(any(), any());
      verify(variableServices, never()).search(any(), any());
    }

    @Test
    public void shouldPreferTheTaskLocalVariableOverTheProcessVariable() {
      // given a task nested in a sub-process: process instance 1 > sub-process 2 > task 3
      givenTasks(task(10L, 1L, 3L));
      givenElementInstances(elementInstance(3L, "1/2/3"));
      givenVariables(
          variable("city", "process", 1L),
          variable("city", "sub-process", 2L),
          variable("city", "task", 3L),
          variable("amount", "process", 1L));

      // when
      final var result = searchWithVariables("city", "amount");

      // then the innermost scope wins for each name
      assertThat(result.items().getFirst().variables())
          .extracting(VariableEntity::name, VariableEntity::value)
          .containsExactlyInAnyOrder(tuple("city", "task"), tuple("amount", "process"));
    }

    @Test
    public void shouldKeepTasksThatHaveNoneOfTheRequestedVariables() {
      // given two tasks, only the first has the variable
      givenTasks(task(10L, 1L, 3L), task(20L, 5L, 7L));
      givenElementInstances(elementInstance(3L, "1/3"), elementInstance(7L, "5/7"));
      givenVariables(variable("city", "Berlin", 1L));

      // when
      final var result = searchWithVariables("city");

      // then no task is dropped; the second one has an empty list, not null
      assertThat(result.items()).hasSize(2);
      assertThat(result.items().get(0).variables())
          .extracting(VariableEntity::value)
          .containsExactly("Berlin");
      assertThat(result.items().get(1).variables()).isEmpty();
    }

    @Test
    public void shouldNotShareVariablesBetweenTasksOfDifferentProcessInstances() {
      // given two tasks, each with its own value of the same name
      givenTasks(task(10L, 1L, 3L), task(20L, 5L, 7L));
      givenElementInstances(elementInstance(3L, "1/3"), elementInstance(7L, "5/7"));
      givenVariables(variable("city", "Berlin", 1L), variable("city", "Paris", 5L));

      // when
      final var result = searchWithVariables("city");

      // then
      assertThat(result.items())
          .extracting(t -> t.variables().getFirst().value())
          .containsExactly("Berlin", "Paris");
    }

    @Test
    public void shouldIgnoreVariablesOutsideTheScopesOfTheReturnedTasks() {
      // given the store returns a variable of a scope that belongs to none of the tasks
      givenTasks(task(10L, 1L, 3L));
      givenElementInstances(elementInstance(3L, "1/3"));
      givenVariables(variable("city", "other tenant", 99L));

      // when
      final var result = searchWithVariables("city");

      // then
      assertThat(result.items().getFirst().variables()).isEmpty();
    }

    @Test
    public void shouldUseTheProcessInstanceAndTaskScopesWhenTheTreePathIsNotAvailable() {
      // given the element instance is not exported yet
      givenTasks(task(10L, 1L, 3L));
      givenElementInstances();
      givenVariables(variable("city", "Berlin", 1L));

      // when
      final var result = searchWithVariables("city");

      // then
      assertThat(result.items().getFirst().variables())
          .extracting(VariableEntity::value)
          .containsExactly("Berlin");
    }

    @Test
    public void shouldUseTheFallbackScopesWhenTheTreePathIsNull() {
      // given the element instance exists but has no tree path
      givenTasks(task(10L, 1L, 3L));
      givenElementInstances(elementInstance(3L, null));
      givenVariables(variable("city", "Berlin", 1L));

      // when
      final var result = searchWithVariables("city");

      // then
      assertThat(result.items().getFirst().variables())
          .extracting(VariableEntity::value)
          .containsExactly("Berlin");
    }

    @Test
    public void shouldUseTheFallbackScopesWhenTheTreePathIsNotMadeOfPlainKeys() {
      // given a very deep path stored in the truncated, prefixed form, next to a normal task
      givenTasks(task(10L, 1L, 3L), task(20L, 5L, 7L));
      givenElementInstances(elementInstance(3L, "PI_1/FNI_3"), elementInstance(7L, "5/7"));
      givenVariables(variable("city", "Berlin", 1L), variable("city", "Paris", 5L));

      // when
      final var result = searchWithVariables("city");

      // then the unusable path does not fail the page, and both tasks are resolved
      assertThat(result.items())
          .extracting(t -> t.variables().getFirst().value())
          .containsExactly("Berlin", "Paris");
    }

    @Test
    public void shouldReturnAVariableOnceWhenItsNameIsRequestedTwice() {
      // given
      givenTasks(task(10L, 1L, 3L));
      givenElementInstances(elementInstance(3L, "1/3"));
      givenVariables(variable("city", "Berlin", 1L));

      // when
      final var result = searchWithVariables("city", "city");

      // then
      assertThat(result.items().getFirst().variables())
          .extracting(VariableEntity::name)
          .containsExactly("city");
    }

    @Test
    public void shouldNotQueryTheStoreForVariablesWhenThePageIsEmpty() {
      // given
      givenTasks();

      // when
      final var result = searchWithVariables("city");

      // then
      assertThat(result.items()).isEmpty();
      verify(elementInstanceServices, never()).search(any(), any());
      verify(variableServices, never()).search(any(), any());
    }

    @Test
    public void shouldQueryTheStoreOncePerPageWhateverTheNumberOfTasks() {
      // given
      givenTasks(task(10L, 1L, 3L), task(20L, 5L, 7L), task(30L, 8L, 9L));
      givenElementInstances(
          elementInstance(3L, "1/3"), elementInstance(7L, "5/7"), elementInstance(9L, "8/9"));
      givenVariables();

      // when
      searchWithVariables("city");

      // then one search for the tasks, one for the tree paths, one for the variables
      verify(client).searchUserTasks(any());
      verify(elementInstanceServices).search(any(), any());
      verify(variableServices).search(any(), any());
    }

    @Test
    public void shouldReadOnlyTheNamedVariablesOfThePageScopesAndOnlyTheirPreview() {
      // given
      givenTasks(task(10L, 1L, 3L), task(20L, 5L, 7L));
      givenElementInstances(elementInstance(3L, "1/2/3"), elementInstance(7L, "5/7"));
      givenVariables();

      // when
      searchWithVariables("city", "amount");

      // then
      final var query = ArgumentCaptor.forClass(VariableQuery.class);
      verify(variableServices).search(query.capture(), any());
      assertThat(query.getValue().filter().nameOperations())
          .containsExactly(Operation.in(List.of("city", "amount")));
      assertThat(query.getValue().filter().scopeKeyOperations()).hasSize(1);
      assertThat(query.getValue().filter().scopeKeyOperations().getFirst().values())
          .containsExactlyInAnyOrder(1L, 2L, 3L, 5L, 7L);
      assertThat(query.getValue().resultConfig().includeFullValue()).isFalse();
    }
  }

  @Nested
  class SearchUserTaskAuditLog {

    @Test
    public void searchAuditLogsShouldThrowExceptionWhenNotAuthorized() {
      // given
      when(client.getUserTask(any(Long.class)))
          .thenThrow(
              new ResourceAccessDeniedException(
                  Authorizations.PROCESS_DEFINITION_READ_USER_TASK_AUTHORIZATION));

      // when
      final ThrowingCallable executable =
          () -> services.searchUserTaskAuditLogs(1L, auditLogSearchQuery().build(), authentication);

      // then
      final var exception =
          (ServiceException)
              assertThatThrownBy(executable).isInstanceOf(ServiceException.class).actual();
      assertThat(exception.getStatus()).isEqualTo(Status.FORBIDDEN);
      verify(client).getUserTask(any(Long.class));
      verify(elementInstanceServices, never()).search(any(), any());
      verify(auditLogServices, never()).search(any(), any());
    }

    @Test
    public void shouldReturnUserTaskAuditLogs() {
      // given
      final var entity = Instancio.create(UserTaskEntity.class);
      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      final var outputEntity = Instancio.create(AuditLogEntity.class);
      when(auditLogServices.search(
              eq(auditLogSearchQuery(q -> q.filter(f -> f.userTaskKeys(entity.userTaskKey())))),
              any()))
          .thenReturn(SearchQueryResult.of(outputEntity));

      // when
      final SearchQueryResult<AuditLogEntity> searchQueryResult =
          services.searchUserTaskAuditLogs(
              entity.userTaskKey(), auditLogSearchQuery().build(), authentication);

      // then
      assertThat(searchQueryResult.items()).containsOnly(outputEntity);
    }
  }

  @Nested
  class GetUserTaskForm {
    @Test
    public void shouldReturnUserTaskForm() {
      // given
      final var entity = Instancio.create(UserTaskEntity.class);
      final var form =
          Instancio.of(FormEntity.class).set(field(FormEntity::formKey), entity.formKey()).create();

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(formServices.getByKey(eq(entity.formKey()), any())).thenReturn(form);

      // when
      final var result = services.getUserTaskForm(entity.userTaskKey(), authentication);

      // then
      assertThat(result).isPresent();
      assertThat(result.get()).isEqualTo(form);
    }

    @Test
    public void shouldReturnEmptyWhenUserTaskHasNoFormKey() {
      // given
      final var entity =
          Instancio.of(UserTaskEntity.class).set(field(UserTaskEntity::formKey), null).create();

      when(client.getUserTask(any(Long.class))).thenReturn(entity);

      // when
      final var result = services.getUserTaskForm(1L, authentication);

      // then
      assertThat(result).isEmpty();
    }
  }

  @Nested
  class GetByKey {

    @Test
    void shouldReturnUserTask() {
      final var entity = Instancio.create(UserTaskEntity.class);

      when(client.getUserTask(any(Long.class))).thenReturn(entity);

      final var searchQueryResult = services.getByKey(entity.userTaskKey(), authentication);

      assertThat(searchQueryResult).isEqualTo(entity);
    }

    @Test
    void shouldReturnUserTaskWithCachedName() {
      final var entity =
          Instancio.of(UserTaskEntity.class)
              .set(field(UserTaskEntity::name), null)
              .set(field(UserTaskEntity::processName), null)
              .create();

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(processCache.getCacheItem(entity.processDefinitionKey()))
          .thenReturn(
              new ProcessCacheItem("ProcessName", Map.of(entity.elementId(), "cached name"), null));

      final var foundEntity = services.getByKey(entity.userTaskKey(), authentication);

      assertThat(foundEntity.name()).isEqualTo("cached name");
    }

    @Test
    void shouldReturnUserTaskWithProcessName() {
      final var entity =
          Instancio.of(UserTaskEntity.class).set(field(UserTaskEntity::processName), null).create();

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(processCache.getCacheItem(entity.processDefinitionKey()))
          .thenReturn(
              new ProcessCacheItem("ProcessName", Map.of(entity.elementId(), "cached name"), null));

      final var foundEntity = services.getByKey(entity.userTaskKey(), authentication);

      assertThat(foundEntity.processName()).isEqualTo("ProcessName");
    }

    @Test
    void shouldReturnUserTaskWithElementIdAsDefaultName() {
      final var entity =
          Instancio.of(UserTaskEntity.class).set(field(UserTaskEntity::name), null).create();

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(processCache.getCacheItem(entity.processDefinitionKey()))
          .thenReturn(
              new ProcessCacheItem("ProcessName", Map.of("unknown-id", "cached name"), null));

      final var foundEntity = services.getByKey(entity.userTaskKey(), authentication);

      assertThat(foundEntity.name()).isEqualTo(entity.elementId());
      assertThat(foundEntity.processName()).isEqualTo(entity.processName());
    }

    @Test
    void shouldReturnUserTaskWithCachedProcessDefinitionVersion() {
      // given - user tasks imported by the Tasklist 8.5/8.6 importer-850 have no version
      final var entity =
          Instancio.of(UserTaskEntity.class)
              .set(field(UserTaskEntity::processDefinitionVersion), null)
              .create();

      when(client.getUserTask(any(Long.class))).thenReturn(entity);
      when(processCache.getCacheItem(entity.processDefinitionKey()))
          .thenReturn(new ProcessCacheItem("ProcessName", Map.of(), 3));

      // when
      final var foundEntity = services.getByKey(entity.userTaskKey(), authentication);

      // then
      assertThat(foundEntity.processDefinitionVersion()).isEqualTo(3);
    }

    @Test
    void shouldThrowExceptionWhenNotAuthorized() {
      final var entity = Instancio.create(UserTaskEntity.class);

      when(client.getUserTask(any(Long.class)))
          .thenThrow(
              new ResourceAccessDeniedException(
                  Authorizations.PROCESS_DEFINITION_READ_USER_TASK_AUTHORIZATION));

      final ThrowingCallable executable =
          () -> services.getByKey(entity.userTaskKey(), authentication);

      final var exception =
          (ServiceException)
              assertThatCode(executable).isInstanceOf(ServiceException.class).actual();
      assertThat(exception.getStatus()).isEqualTo(Status.FORBIDDEN);
      verify(client).getUserTask(any(Long.class));
    }
  }

  @Nested
  class Search {

    @Test
    void shouldReturnUserTask() {
      final var entity = Instancio.create(UserTaskEntity.class);
      when(client.searchUserTasks(any())).thenReturn(SearchQueryResult.of(entity));

      final var searchQueryResult = services.search(UserTaskQuery.of(q -> q), authentication);

      assertThat(searchQueryResult.items()).contains(entity);
    }

    @Test
    void shouldReturnUserTaskWithCachedName() {
      final var entity =
          Instancio.of(UserTaskEntity.class).set(field(UserTaskEntity::name), null).create();
      when(client.searchUserTasks(any())).thenReturn(SearchQueryResult.of(entity));
      when(processCache.getCacheItems(Set.of(entity.processDefinitionKey())))
          .thenReturn(
              ProcessCacheResult.of(
                  entity.processDefinitionKey(),
                  "ProcessName",
                  entity.elementId(),
                  "cached name",
                  entity.processDefinitionVersion()));

      final var searchQueryResult = services.search(UserTaskQuery.of(q -> q), authentication);

      assertThat(searchQueryResult.items()).contains(entity.withName("cached name"));
    }

    @Test
    void shouldReturnUserTaskWithProcessName() {
      final var entity =
          Instancio.of(UserTaskEntity.class).set(field(UserTaskEntity::processName), null).create();
      when(client.searchUserTasks(any())).thenReturn(SearchQueryResult.of(entity));
      when(processCache.getCacheItems(Set.of(entity.processDefinitionKey())))
          .thenReturn(
              ProcessCacheResult.of(
                  entity.processDefinitionKey(),
                  "ProcessName",
                  entity.elementId(),
                  "cached name",
                  entity.processDefinitionVersion()));

      final var searchQueryResult = services.search(UserTaskQuery.of(q -> q), authentication);

      assertThat(searchQueryResult.items()).contains(entity.withProcessName("ProcessName"));
    }

    @Test
    void shouldReturnUserTaskWithElementIdAsDefaultName() {
      final var entity =
          Instancio.of(UserTaskEntity.class).set(field(UserTaskEntity::name), null).create();
      when(client.searchUserTasks(any())).thenReturn(SearchQueryResult.of(entity));

      final var searchQueryResult = services.search(UserTaskQuery.of(q -> q), authentication);

      assertThat(searchQueryResult.items()).contains(entity.withName(entity.elementId()));
    }

    @Test
    void shouldReturnUserTaskWithCachedProcessDefinitionVersion() {
      // given - user tasks imported by the Tasklist 8.5/8.6 importer-850 have no version
      final var entity =
          Instancio.of(UserTaskEntity.class)
              .set(field(UserTaskEntity::processDefinitionVersion), null)
              .create();
      when(client.searchUserTasks(any())).thenReturn(SearchQueryResult.of(entity));
      when(processCache.getCacheItems(Set.of(entity.processDefinitionKey())))
          .thenReturn(
              new ProcessCacheResult(
                  Map.of(
                      entity.processDefinitionKey(),
                      new ProcessCacheItem("ProcessName", Map.of(), 3))));

      // when
      final var searchQueryResult = services.search(UserTaskQuery.of(q -> q), authentication);

      // then
      assertThat(searchQueryResult.items())
          .singleElement()
          .extracting(UserTaskEntity::processDefinitionVersion)
          .isEqualTo(3);
    }
  }

  @Nested
  class LookupUserTask {

    private StubbedBrokerClient brokerClient;
    private UserTaskServices lookupServices;

    @BeforeEach
    void setUp() {
      brokerClient = new StubbedBrokerClient();
      final var executorProvider = mock(ApiServicesExecutorProvider.class);
      when(executorProvider.getExecutor()).thenReturn(ForkJoinPool.commonPool());
      lookupServices =
          new UserTaskServices(
              PHYSICAL_TENANT_ID,
              brokerClient,
              mock(SecurityContextProvider.class),
              client,
              formServices,
              elementInstanceServices,
              variableServices,
              auditLogServices,
              processCache,
              executorProvider,
              mock(BrokerRequestAuthorizationConverter.class));
    }

    @Test
    void shouldSendLookupRequestForTheUserTask() {
      // given
      brokerClient.registerHandler(
          BrokerUserTaskLookupRequest.class,
          request -> new BrokerResponse<>(new UserTaskLookupRecord()));

      // when
      lookupServices.lookupUserTask(123L, List.of("recommendation"), authentication).join();

      // then
      final BrokerUserTaskLookupRequest request = brokerClient.getSingleBrokerRequest();
      assertThat(request.getKey()).isEqualTo(123L);
      assertThat(request.getRequestWriter().getFetchVariables()).containsExactly("recommendation");
    }

    @Test
    void shouldReturnTheLookupResponseOfTheEngine() {
      // given
      final var response =
          new UserTaskLookupRecord()
              .setUserTask(new UserTaskRecord().setUserTaskKey(123L))
              .setLifecycleState(UserTaskLifecycleState.CREATED);
      brokerClient.registerHandler(
          BrokerUserTaskLookupRequest.class, request -> new BrokerResponse<>(response));

      // when
      final var result = lookupServices.lookupUserTask(123L, List.of(), authentication).join();

      // then
      assertThat(result.getUserTask().getUserTaskKey()).isEqualTo(123L);
      assertThat(result.getLifecycleState()).isEqualTo(UserTaskLifecycleState.CREATED);
    }
  }
}
