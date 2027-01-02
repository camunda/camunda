/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.instancio.Select.field;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.FlowNodeInstanceSearchClient;
import io.camunda.search.clients.WaitStateSearchClient;
import io.camunda.search.entities.FlowNodeInstanceEntity;
import io.camunda.search.entities.IncidentEntity;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.entities.WaitStateEntity;
import io.camunda.search.exception.ResourceAccessDeniedException;
import io.camunda.search.query.ElementInstanceWaitStateQuery;
import io.camunda.search.query.FlowNodeInstanceQuery;
import io.camunda.search.query.IncidentQuery;
import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.VariableQuery;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.service.authorization.Authorizations;
import io.camunda.service.cache.ProcessCache;
import io.camunda.service.cache.ProcessCacheItem;
import io.camunda.service.cache.ProcessCacheResult;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import java.util.Map;
import java.util.Set;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.instancio.Instancio;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

public final class ElementInstanceServiceTest {

  private static final String PHYSICAL_TENANT_ID = "test-tenant";
  private ElementInstanceServices services;
  private FlowNodeInstanceSearchClient client;
  private WaitStateSearchClient waitStateSearchClient;
  private ProcessCache processCache;
  @Mock private IncidentServices incidentServices;
  private VariableServices variableServices;
  @Mock private CamundaAuthentication authentication;

  @BeforeEach
  public void before() {
    client = mock(FlowNodeInstanceSearchClient.class);
    waitStateSearchClient = mock(WaitStateSearchClient.class);
    processCache = mock(ProcessCache.class);
    incidentServices = mock(IncidentServices.class);
    variableServices = mock(VariableServices.class);
    services =
        new ElementInstanceServices(
            PHYSICAL_TENANT_ID,
            mock(BrokerClient.class),
            mock(SecurityContextProvider.class),
            client,
            waitStateSearchClient,
            processCache,
            incidentServices,
            variableServices,
            mock(ApiServicesExecutorProvider.class),
            null);

    when(client.withSecurityContext(any())).thenReturn(client);
    when(waitStateSearchClient.withSecurityContext(any())).thenReturn(waitStateSearchClient);
    when(processCache.getCacheItems(any())).thenReturn(ProcessCacheResult.EMPTY);
  }

  @Nested
  class SearchWaitStates {

    @Test
    void shouldReturnWaitStates() {
      // given
      final var entity = Instancio.create(WaitStateEntity.class);
      when(waitStateSearchClient.searchWaitStates(any())).thenReturn(SearchQueryResult.of(entity));

      // when
      final var result =
          services.searchWaitStates(ElementInstanceWaitStateQuery.of(q -> q), authentication);

      // then
      assertThat(result.items()).containsExactly(entity);
    }
  }

  @Nested
  class Search {

    @Test
    public void shouldReturnElementInstance() {
      // given
      final var entity = Instancio.create(FlowNodeInstanceEntity.class);
      when(client.searchFlowNodeInstances(any())).thenReturn(SearchQueryResult.of(entity));

      // when
      final var searchQueryResult =
          services.search(
              SearchQueryBuilders.flownodeInstanceSearchQuery().build(), authentication);

      // then
      assertThat(searchQueryResult.items()).contains(entity);
    }

    @Test
    void shouldReturnElementInstanceWithCachedName() {
      final var entity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .create();
      when(client.searchFlowNodeInstances(any())).thenReturn(SearchQueryResult.of(entity));
      when(processCache.getCacheItems(Set.of(entity.processDefinitionKey())))
          .thenReturn(
              ProcessCacheResult.of(
                  entity.processDefinitionKey(),
                  "ProcessName",
                  entity.flowNodeId(),
                  "cached name",
                  1));

      final var searchQueryResult =
          services.search(FlowNodeInstanceQuery.of(q -> q), authentication);

      assertThat(searchQueryResult.items()).contains(entity.withFlowNodeName("cached name"));
    }

    @Test
    void shouldNotLookUpCacheForElementInstanceWithoutProcessDefinitionKey() {
      // given - element instances imported by Operate 8.1.7 and earlier have no definition key
      final var legacy =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .set(field(FlowNodeInstanceEntity::processDefinitionKey), null)
              .create();
      final var current =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .create();
      when(client.searchFlowNodeInstances(any())).thenReturn(SearchQueryResult.of(legacy, current));
      when(processCache.getCacheItems(Set.of(current.processDefinitionKey())))
          .thenReturn(
              ProcessCacheResult.of(
                  current.processDefinitionKey(),
                  "ProcessName",
                  current.flowNodeId(),
                  "cached name",
                  1));

      // when
      final var searchQueryResult =
          services.search(FlowNodeInstanceQuery.of(q -> q), authentication);

      // then
      verify(processCache).getCacheItems(Set.of(current.processDefinitionKey()));
      assertThat(searchQueryResult.items())
          .containsExactly(
              legacy.withFlowNodeName(legacy.flowNodeId()),
              current.withFlowNodeName("cached name"));
    }

    @Test
    void shouldReturnElementIdAsNameWhenNoElementInstanceHasProcessDefinitionKey() {
      // given - a page of only element instances imported by Operate 8.1.7 and earlier
      final var legacy =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .set(field(FlowNodeInstanceEntity::processDefinitionKey), null)
              .create();
      when(client.searchFlowNodeInstances(any())).thenReturn(SearchQueryResult.of(legacy));

      // when
      final var searchQueryResult =
          services.search(FlowNodeInstanceQuery.of(q -> q), authentication);

      // then
      assertThat(searchQueryResult.items())
          .containsExactly(legacy.withFlowNodeName(legacy.flowNodeId()));
      verifyNoInteractions(processCache);
    }

    @Test
    void shouldReturnElementInstanceWithElementIdAsDefaultName() {
      final var entity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .create();

      when(client.searchFlowNodeInstances(any())).thenReturn(SearchQueryResult.of(entity));

      final var searchQueryResult =
          services.search(FlowNodeInstanceQuery.of(q -> q), authentication);

      assertThat(searchQueryResult.items()).contains(entity.withFlowNodeName(entity.flowNodeId()));
    }
  }

  @Nested
  class GetByKey {

    @Test
    public void shouldReturnFlowNodeInstanceByKey() {
      // given
      final var entity = Instancio.create(FlowNodeInstanceEntity.class);
      when(client.getFlowNodeInstance(any(Long.class))).thenReturn(entity);

      // when
      final var searchQueryResult = services.getByKey(entity.flowNodeInstanceKey(), authentication);

      // then
      assertThat(searchQueryResult).isEqualTo(entity);
    }

    @Test
    public void getByKeyShouldThrowForbiddenExceptionIfNotAuthorized() {
      // given
      final var entity = Instancio.create(FlowNodeInstanceEntity.class);
      when(client.getFlowNodeInstance(any(Long.class)))
          .thenThrow(
              new ResourceAccessDeniedException(
                  Authorizations.ELEMENT_INSTANCE_READ_AUTHORIZATION));

      // when
      final ThrowingCallable executeGetByKey =
          () -> services.getByKey(entity.flowNodeInstanceKey(), authentication);
      // then
      final var exception =
          (ServiceException)
              assertThatThrownBy(executeGetByKey).isInstanceOf(ServiceException.class).actual();
      assertThat(exception.getMessage())
          .isEqualTo(
              "Unauthorized to perform operation 'READ_PROCESS_INSTANCE' on resource 'PROCESS_DEFINITION'");
      assertThat(exception.getStatus()).isEqualTo(Status.FORBIDDEN);
    }

    @Test
    public void shouldReturnFlowNodeInstanceWithCachedName() {
      // given
      final var entity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .create();

      when(client.getFlowNodeInstance(any(Long.class))).thenReturn(entity);
      when(processCache.getCacheItem(entity.processDefinitionKey()))
          .thenReturn(
              new ProcessCacheItem(
                  "ProcessName", Map.of(entity.flowNodeId(), "cached name"), null));

      // when
      final var foundEntity = services.getByKey(entity.flowNodeInstanceKey(), authentication);

      // then
      assertThat(foundEntity.flowNodeName()).isEqualTo("cached name");
    }

    @Test
    public void shouldReturnFlowNodeInstanceWithElementIdAsDefaultName() {
      // given
      final var entity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .create();

      when(client.getFlowNodeInstance(any(Long.class))).thenReturn(entity);
      when(processCache.getCacheItem(entity.processDefinitionKey()))
          .thenReturn(
              new ProcessCacheItem("ProcessName", Map.of("unknown-id", "cached name"), null));

      // when
      final var foundEntity = services.getByKey(entity.flowNodeInstanceKey(), authentication);

      // then
      assertThat(foundEntity.flowNodeName()).isEqualTo(entity.flowNodeId());
    }

    @Test
    public void shouldReturnFlowNodeInstanceWithoutProcessDefinitionKey() {
      // given - element instances imported by Operate 8.1.7 and earlier have no definition key
      final var entity =
          Instancio.of(FlowNodeInstanceEntity.class)
              .set(field(FlowNodeInstanceEntity::flowNodeName), null)
              .set(field(FlowNodeInstanceEntity::processDefinitionKey), null)
              .create();

      when(client.getFlowNodeInstance(any(Long.class))).thenReturn(entity);

      // when
      final var foundEntity = services.getByKey(entity.flowNodeInstanceKey(), authentication);

      // then
      assertThat(foundEntity.flowNodeName()).isEqualTo(entity.flowNodeId());
      verifyNoInteractions(processCache);
    }

    @Nested
    class SearchIncidents {
      @Test
      void shouldReturnIncidentsForValidQuery() {
        // given
        final long elementInstanceKey = 123L;
        final IncidentQuery query = IncidentQuery.of(q -> q);
        final FlowNodeInstanceEntity elementInstance =
            Instancio.of(FlowNodeInstanceEntity.class)
                .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), elementInstanceKey)
                .create();

        when(client.getFlowNodeInstance(any(Long.class))).thenReturn(elementInstance);
        when(processCache.getCacheItem(elementInstance.processDefinitionKey()))
            .thenReturn(
                new ProcessCacheItem("ProcessName", Map.of("unknown-id", "cached name"), null));
        final IncidentEntity incident =
            Instancio.of(IncidentEntity.class)
                .set(field(IncidentEntity::flowNodeInstanceKey), elementInstanceKey)
                .create();

        final SearchQueryResult<IncidentEntity> result = SearchQueryResult.of(incident);
        when(incidentServices.search(any(IncidentQuery.class), any())).thenReturn(result);
        // when
        final var searchResult =
            services.searchIncidents(elementInstanceKey, query, authentication);
        // then
        assertThat(searchResult.items()).containsExactly(incident);
      }

      @Test
      void shouldReturnEmptyListIfNoIncidentsFound() {
        // given
        final long elementInstanceKey = 456L;
        final IncidentQuery query = IncidentQuery.of(q -> q);
        final SearchQueryResult<IncidentEntity> result = SearchQueryResult.of();
        final var entity = Instancio.create(FlowNodeInstanceEntity.class);
        when(client.getFlowNodeInstance(any(Long.class))).thenReturn(entity);
        when(incidentServices.search(any(IncidentQuery.class), any())).thenReturn(result);
        // when
        final var searchResult =
            services.searchIncidents(elementInstanceKey, query, authentication);
        // then
        assertThat(searchResult.items()).isEmpty();
      }
    }
  }

  @Nested
  class SearchEffectiveVariables {

    @Test
    void shouldReturnTheInnermostValueOfEachVariable() {
      // given - "city" on the process instance (1) and on the element instance (3)
      givenElementInstance(3L, "1/2/3");
      final var processCity = variable(100L, "city", "Munich", 1L);
      final var processZip = variable(101L, "zip", "80331", 1L);
      final var localCity = variable(102L, "city", "Berlin", 3L);
      when(variableServices.search(any(), any()))
          .thenReturn(SearchQueryResult.of(processCity, processZip, localCity));

      // when
      final var result =
          services.searchEffectiveVariables(
              3L, SearchQueryBuilders.variableSearchQuery().build(), authentication);

      // then
      assertThat(result.total()).isEqualTo(2);
      assertThat(result.items())
          .extracting(VariableEntity::name, VariableEntity::value)
          .containsExactlyInAnyOrder(tuple("city", "Berlin"), tuple("zip", "80331"));
    }

    @Test
    void shouldReadTheVariablesOfEveryScopeOfTheTreePathWithoutTheCallerAuthorization() {
      // given
      givenElementInstance(3L, "1/2/3");
      when(variableServices.search(any(), any())).thenReturn(SearchQueryResult.of());

      // when
      services.searchEffectiveVariables(
          3L, SearchQueryBuilders.variableSearchQuery().build(), authentication);

      // then
      final var query = ArgumentCaptor.forClass(VariableQuery.class);
      verify(variableServices).search(query.capture(), eq(CamundaAuthentication.anonymous()));
      assertThat(query.getValue().filter().scopeKeyOperations()).hasSize(1);
      assertThat(query.getValue().filter().scopeKeyOperations().getFirst().values())
          .containsExactly(1L, 2L, 3L);
    }

    @Test
    void shouldReturnTheRemainingVariablesWhenThePageLimitIsTheLargestInteger() {
      // given - from + limit does not fit in an int
      givenElementInstance(3L, "1/3");
      when(variableServices.search(any(), any()))
          .thenReturn(
              SearchQueryResult.of(
                  variable(100L, "a", "1", 1L),
                  variable(101L, "b", "2", 1L),
                  variable(102L, "c", "3", 3L)));

      // when
      final var result =
          services.searchEffectiveVariables(
              3L,
              SearchQueryBuilders.variableSearchQuery()
                  .page(p -> p.from(1).size(Integer.MAX_VALUE))
                  .build(),
              authentication);

      // then
      assertThat(result.total()).isEqualTo(3);
      assertThat(result.items()).extracting(VariableEntity::name).containsExactly("b", "c");
    }

    @Test
    void shouldNotReadVariablesWhenTheElementInstanceIsNotAuthorized() {
      // given
      when(client.getFlowNodeInstance(any(Long.class)))
          .thenThrow(
              new ResourceAccessDeniedException(
                  Authorizations.ELEMENT_INSTANCE_READ_AUTHORIZATION));

      // when
      final ThrowingCallable executable =
          () ->
              services.searchEffectiveVariables(
                  3L, SearchQueryBuilders.variableSearchQuery().build(), authentication);

      // then
      final var exception =
          (ServiceException)
              assertThatThrownBy(executable).isInstanceOf(ServiceException.class).actual();
      assertThat(exception.getStatus()).isEqualTo(Status.FORBIDDEN);
      verify(variableServices, never()).search(any(), any());
    }

    private void givenElementInstance(final long key, final String treePath) {
      when(client.getFlowNodeInstance(key))
          .thenReturn(
              Instancio.of(FlowNodeInstanceEntity.class)
                  .set(field(FlowNodeInstanceEntity::flowNodeInstanceKey), key)
                  .set(field(FlowNodeInstanceEntity::treePath), treePath)
                  .create());
    }

    private VariableEntity variable(
        final long key, final String name, final String value, final long scopeKey) {
      return new VariableEntity(key, name, value, value, false, scopeKey, 1L, 1L, "p", "t");
    }
  }
}
