/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.CaseSearchClient;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.auth.SecurityContext;
import io.camunda.security.core.auth.condition.AnyOfAuthorizationCondition;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public final class CaseServicesTest {

  private static final String PHYSICAL_TENANT_ID = "test-tenant";
  private CamundaAuthentication authentication;
  private SecurityContextProvider securityContextProvider;
  private CaseSearchClient client;
  private CaseServices services;

  @BeforeEach
  public void before() {
    authentication = mock(CamundaAuthentication.class);
    securityContextProvider = mock(SecurityContextProvider.class);
    client = mock(CaseSearchClient.class);
    when(client.withSecurityContext(any())).thenReturn(client);
    services =
        new CaseServices(
            PHYSICAL_TENANT_ID,
            mock(BrokerClient.class),
            securityContextProvider,
            client,
            mock(ApiServicesExecutorProvider.class),
            null);
  }

  @Test
  public void shouldGetCaseWithCaseReadAuthorizations() {
    // given
    final var entity =
        new CaseEntity(42L, 24L, "loan", "tenant", null, null, CaseState.ACTIVE, List.of());
    final var securityContext = mock(SecurityContext.class);
    final var scopedClient = mock(CaseSearchClient.class);
    when(securityContextProvider.provideSecurityContext(
            authentication, CaseServices.CASE_READ_AUTHORIZATIONS))
        .thenReturn(securityContext);
    when(client.withSecurityContext(securityContext)).thenReturn(scopedClient);
    when(scopedClient.getCase(entity.caseKey())).thenReturn(entity);

    // when
    final var result = services.getByKey(entity.caseKey(), authentication);

    // then
    assertThat(result).isEqualTo(entity);
    verify(securityContextProvider)
        .provideSecurityContext(authentication, CaseServices.CASE_READ_AUTHORIZATIONS);
  }

  @Test
  public void shouldSearchCasesWithCaseReadAuthorizations() {
    // given
    final var securityContext = mock(SecurityContext.class);
    when(securityContextProvider.provideSecurityContext(
            authentication, CaseServices.CASE_READ_AUTHORIZATIONS))
        .thenReturn(securityContext);
    final var caseEntity =
        new CaseEntity(1L, 2L, "loan", "tenant", null, null, CaseState.ACTIVE, List.of());
    final var result = new SearchQueryResult<>(1, false, List.of(caseEntity), null, null);
    final var query = new CaseQuery.Builder().build();
    when(client.searchCases(query)).thenReturn(result);

    // when
    final var searchResult = services.search(query, authentication);

    // then
    assertThat(searchResult).isEqualTo(result);
    verify(securityContextProvider)
        .provideSecurityContext(authentication, CaseServices.CASE_READ_AUTHORIZATIONS);
    verify(client).withSecurityContext(securityContext);
  }

  @Test
  public void shouldAuthorizeCaseReadsWithReadCaseOrReadProcessInstanceOnTheProcessDefinition() {
    // given
    final var entity =
        new CaseEntity(42L, 24L, "loan", "tenant", null, null, CaseState.ACTIVE, List.of());

    // when
    final var condition = CaseServices.CASE_READ_AUTHORIZATIONS;

    // then
    assertThat(condition).isInstanceOf(AnyOfAuthorizationCondition.class);
    assertThat(condition.authorizations())
        .extracting(RequiredAuthorization::resourceType, RequiredAuthorization::permissionType)
        .containsExactly(
            tuple(AuthorizationResourceType.PROCESS_DEFINITION, PermissionType.READ_CASE),
            tuple(
                AuthorizationResourceType.PROCESS_DEFINITION,
                PermissionType.READ_PROCESS_INSTANCE));
    assertThat(condition.authorizations())
        .allSatisfy(
            authorization -> assertThat(resourceIdOf(authorization, entity)).isEqualTo("loan"));
  }

  @SuppressWarnings("unchecked")
  private static String resourceIdOf(
      final RequiredAuthorization<?> authorization, final CaseEntity entity) {
    return ((RequiredAuthorization<CaseEntity>) authorization).resourceIdSupplier().apply(entity);
  }
}
