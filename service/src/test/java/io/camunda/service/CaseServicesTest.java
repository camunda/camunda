/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.CaseSearchClient;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.auth.SecurityContext;
import io.camunda.service.authorization.Authorizations;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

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
  public void shouldGetCaseWithReadAuthorizationOnItsProcessDefinition() {
    // given
    final var entity =
        new CaseEntity(42L, 24L, "loan", "tenant", null, null, CaseState.ACTIVE, List.of());
    final var securityContext = mock(SecurityContext.class);
    final var scopedClient = mock(CaseSearchClient.class);
    when(securityContextProvider.provideSecurityContext(
            eq(authentication), any(RequiredAuthorization.class)))
        .thenReturn(securityContext);
    when(client.withSecurityContext(securityContext)).thenReturn(scopedClient);
    when(scopedClient.getCase(entity.caseKey())).thenReturn(entity);

    // when
    final var result = services.getByKey(entity.caseKey(), authentication);

    // then
    assertThat(result).isEqualTo(entity);
    verify(scopedClient).getCase(entity.caseKey());
    final ArgumentCaptor<RequiredAuthorization<CaseEntity>> captor = ArgumentCaptor.captor();
    verify(securityContextProvider).provideSecurityContext(eq(authentication), captor.capture());
    final var required = captor.getValue();
    assertThat(required.resourceType())
        .isEqualTo(Authorizations.CASE_READ_AUTHORIZATION.resourceType());
    assertThat(required.permissionType())
        .isEqualTo(Authorizations.CASE_READ_AUTHORIZATION.permissionType());
    assertThat(required.resourceIdSupplier().apply(entity)).isEqualTo("loan");
  }

  @Test
  public void shouldSearchCasesWithReadProcessInstanceAuthorization() {
    // given
    final var securityContext = mock(SecurityContext.class);
    when(securityContextProvider.provideSecurityContext(
            authentication, Authorizations.CASE_READ_AUTHORIZATION))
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
        .provideSecurityContext(authentication, Authorizations.CASE_READ_AUTHORIZATION);
    verify(client).withSecurityContext(securityContext);
  }
}
