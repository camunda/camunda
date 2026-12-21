/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_DATA_SOURCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.TenantDto;
import io.camunda.optimize.rest.exceptions.NotAuthorizedException;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class StoreTenantResolverTest {

  private final CamundaAuthenticationProvider provider = mock(CamundaAuthenticationProvider.class);
  private final TenantRepository tenants = mock(TenantRepository.class);

  @SuppressWarnings("unchecked")
  private final ObjectProvider<CamundaAuthenticationProvider> providers =
      mock(ObjectProvider.class);

  private final StoreTenantResolver resolver = new StoreTenantResolver(providers, tenants);

  @BeforeEach
  void authenticate() {
    when(provider.hasAuthentication()).thenReturn(true);
  }

  @Test
  void shouldNameTheTenantsOfThePrincipalFromTheStoreAndSkipOnesTheStoreDoesNotHave() {
    // given
    when(providers.getIfAvailable()).thenReturn(provider);
    when(provider.getCamundaAuthentication())
        .thenReturn(
            CamundaAuthentication.of(b -> b.user("alice").tenants(List.of("analysts", "ghost"))));
    when(tenants.getByIds(List.of("analysts", "ghost")))
        .thenReturn(
            List.of(
                new io.camunda.optimize.dto.optimize.access.TenantDto(
                    "analysts", "Analysts", null)));

    // when
    final List<TenantDto> result = resolver.currentUserTenants();

    // then
    assertThat(result).containsExactly(new TenantDto("analysts", "Analysts", ZEEBE_DATA_SOURCE));
  }

  @Test
  void shouldGiveTheTenantIdsOfThePrincipalWithoutReadingTheStore() {
    // given
    when(providers.getIfAvailable()).thenReturn(provider);
    when(provider.getCamundaAuthentication())
        .thenReturn(
            CamundaAuthentication.of(b -> b.user("alice").tenants(List.of("analysts", "ghost"))));

    // when
    final List<String> result = resolver.currentUserTenantIds();

    // then
    assertThat(result).containsExactly("analysts", "ghost");
    verifyNoInteractions(tenants);
  }

  @Test
  void shouldFollowTheTenantsOfTheCurrentAuthenticationWhenCslRebuildsIt() {
    // given an authentication with a tenant, then one rebuilt after the membership was removed
    when(providers.getIfAvailable()).thenReturn(provider);
    when(provider.getCamundaAuthentication())
        .thenReturn(CamundaAuthentication.of(b -> b.user("alice").tenants(List.of("analysts"))))
        .thenReturn(CamundaAuthentication.of(b -> b.user("alice").tenants(List.of())));

    // when / then
    assertThat(resolver.currentUserTenantIds()).containsExactly("analysts");
    assertThat(resolver.currentUserTenantIds()).isEmpty();
  }

  @Test
  void shouldHaveNoTenantsForAnAnonymousRequest() {
    // given
    when(providers.getIfAvailable()).thenReturn(provider);
    when(provider.getCamundaAuthentication()).thenReturn(CamundaAuthentication.anonymous());

    // when / then
    assertThat(resolver.currentUserTenants()).isEmpty();
    assertThat(resolver.currentUserTenantIds()).isEmpty();
  }

  @Test
  void shouldRejectARequestWithoutAnAuthentication() {
    // given
    when(providers.getIfAvailable()).thenReturn(provider);
    when(provider.hasAuthentication()).thenReturn(false);

    // when / then
    assertThatThrownBy(resolver::currentUserTenantIds).isInstanceOf(NotAuthorizedException.class);
    verifyNoInteractions(tenants);
  }

  @Test
  void shouldHaveNoTenantsWithoutAnAuthenticationProvider() {
    // given
    when(providers.getIfAvailable()).thenReturn(null);

    // when / then
    assertThat(resolver.currentUserTenants()).isEmpty();
  }
}
