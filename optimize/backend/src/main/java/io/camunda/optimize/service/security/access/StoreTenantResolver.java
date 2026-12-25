/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.db.DatabaseConstants.ZEEBE_DATA_SOURCE;

import io.camunda.optimize.dto.optimize.TenantDto;
import io.camunda.optimize.rest.exceptions.NotAuthorizedException;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Tenants of the authenticated principal when Optimize's own store decides access: the ids come
 * from the authentication CSL holds, which it resolves through {@link StoreMembershipAdapter}, and
 * the names from the tenant store.
 *
 * <p>The ids are not read live. A bearer token is resolved on each request, but a login session
 * keeps its authentication until CSL rebuilds it, every {@code authenticationRefreshInterval}.
 * Until then, a removed membership or a deleted tenant still passes the checks on an explicit
 * tenant id, while listings already skip a tenant the store no longer has.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class StoreTenantResolver {

  private final ObjectProvider<CamundaAuthenticationProvider> authenticationProvider;
  private final TenantRepository tenantRepository;

  public StoreTenantResolver(
      final ObjectProvider<CamundaAuthenticationProvider> authenticationProvider,
      final TenantRepository tenantRepository) {
    this.authenticationProvider = authenticationProvider;
    this.tenantRepository = tenantRepository;
  }

  /**
   * The ids of the tenants of the current principal. CSL resolves them once per authentication and
   * keeps them for the request, so this reads no database and is the one to use in access checks.
   */
  public List<String> currentUserTenantIds() {
    final CamundaAuthentication authentication = currentAuthentication();
    return authentication == null ? List.of() : authentication.authenticatedTenantIds();
  }

  /** Tenants of the current principal; a tenant id that has no tenant in the store is skipped. */
  public List<TenantDto> currentUserTenants() {
    return tenantRepository.getByIds(currentUserTenantIds()).stream()
        .map(tenant -> new TenantDto(tenant.tenantId(), tenant.name(), ZEEBE_DATA_SOURCE))
        .toList();
  }

  private CamundaAuthentication currentAuthentication() {
    final CamundaAuthenticationProvider provider = authenticationProvider.getIfAvailable();
    if (provider == null) {
      return null;
    }
    if (!provider.hasAuthentication()) {
      throw new NotAuthorizedException("Could not extract the authentication of the request");
    }
    final CamundaAuthentication authentication = provider.getCamundaAuthentication();
    return authentication == null || authentication.isAnonymous() ? null : authentication;
  }
}
