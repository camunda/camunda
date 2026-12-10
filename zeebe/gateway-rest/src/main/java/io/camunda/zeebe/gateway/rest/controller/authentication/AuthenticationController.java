/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller.authentication;

import static io.camunda.gateway.mapping.http.search.SearchQueryResponseMapper.toAnonymousCamundaUser;
import static io.camunda.gateway.mapping.http.search.SearchQueryResponseMapper.toCamundaUser;
import static io.camunda.zeebe.gateway.rest.mapper.RestErrorMapper.mapErrorToResponse;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.gateway.mapping.http.search.SearchQueryRequestMapper;
import io.camunda.gateway.mapping.http.search.SearchQueryResponseMapper;
import io.camunda.gateway.protocol.model.AuthorizationSearchQuery;
import io.camunda.gateway.protocol.model.CamundaUserResult;
import io.camunda.gateway.protocol.model.OwnAuthorizationSearchResult;
import io.camunda.search.entities.TenantEntity;
import io.camunda.search.query.AuthorizationQuery;
import io.camunda.search.query.TenantQuery;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.core.port.in.CamundaUserPort;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.spring.spi.WebAppAuthorizationEnabledPort;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.spring.utils.ConditionalOnSecondaryStorageEnabled;
import io.camunda.zeebe.gateway.rest.annotation.CamundaGetMapping;
import io.camunda.zeebe.gateway.rest.annotation.CamundaPostMapping;
import io.camunda.zeebe.gateway.rest.annotation.PhysicalTenantId;
import io.camunda.zeebe.gateway.rest.controller.CamundaRestController;
import io.camunda.zeebe.gateway.rest.mapper.RestErrorMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

@Profile("consolidated-auth")
@CamundaRestController
@ConditionalOnSecondaryStorageEnabled
@RequestMapping("/v2/authentication")
public class AuthenticationController {
  private final CamundaUserPort camundaUserPort;
  private final ServiceRegistry serviceRegistry;
  private final CamundaAuthenticationProvider authenticationProvider;
  private final CamundaSecurityLibraryProperties securityProperties;
  private final WebAppAuthorizationEnabledPort authorizationEnabled;

  public AuthenticationController(
      final CamundaUserPort camundaUserPort,
      final ServiceRegistry serviceRegistry,
      final CamundaAuthenticationProvider authenticationProvider,
      final CamundaSecurityLibraryProperties securityProperties,
      final ObjectProvider<WebAppAuthorizationEnabledPort> authorizationEnabled) {
    this.camundaUserPort = camundaUserPort;
    this.serviceRegistry = serviceRegistry;
    this.authenticationProvider = authenticationProvider;
    this.securityProperties = securityProperties;
    this.authorizationEnabled =
        authorizationEnabled.getIfAvailable(
            () -> request -> securityProperties.getAuthorizations().isEnabled());
  }

  /**
   * Returns the current user. A caller without an identity gets 401 on a protected API. On an
   * unprotected API no credentials can authenticate it, so it gets an anonymous result instead.
   */
  @CamundaGetMapping(path = "/me")
  public ResponseEntity<CamundaUserResult> getCurrentUser() {
    final var authenticatedUser = camundaUserPort.getCurrentUser();
    if (authenticatedUser == null) {
      return isAnonymousOnUnprotectedApi()
          ? ResponseEntity.ok(toAnonymousCamundaUser())
          : ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    final var tenants = resolveTenants(authenticatedUser.tenants());
    return ResponseEntity.ok(toCamundaUser(authenticatedUser, tenants));
  }

  /**
   * Returns the current authenticated principal's own authorization records — those granted
   * directly to the user or client, as well as those reachable via a group, role, or mapping rule
   * the principal belongs to.
   *
   * <p>Unlike {@code POST /v2/authorizations/search}, this endpoint requires no {@code
   * AUTHORIZATION:READ} permission: seeing which authorizations apply to yourself is always
   * allowed. On a protected API it returns 401 for anonymous/unauthenticated callers, mirroring
   * {@link #getCurrentUser()}. On an unprotected API anonymous callers get an empty result instead.
   *
   * <p>{@code authorizationsEnabled} is the flag of the request's physical tenant, the same one the
   * web app access check uses.
   */
  @CamundaPostMapping(path = "/me/authorizations/search")
  public ResponseEntity<OwnAuthorizationSearchResult> searchOwnAuthorizations(
      @PhysicalTenantId final String physicalTenantId,
      @RequestBody(required = false) final AuthorizationSearchQuery query,
      final HttpServletRequest request) {
    if (!authenticationProvider.hasAuthentication()) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    final var authentication = authenticationProvider.getCamundaAuthentication();
    if (authentication.isAnonymous() && securityProperties.isApiProtected()) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    return SearchQueryRequestMapper.toAuthorizationQuery(query)
        .fold(
            RestErrorMapper::mapProblemToResponse,
            q ->
                searchOwn(
                    physicalTenantId,
                    q,
                    authentication,
                    authorizationEnabled.isAuthorizationEnabled(request)));
  }

  private boolean isAnonymousOnUnprotectedApi() {
    return authenticationProvider.hasAuthentication()
        && authenticationProvider.getCamundaAuthentication().isAnonymous()
        && !securityProperties.isApiProtected();
  }

  private ResponseEntity<OwnAuthorizationSearchResult> searchOwn(
      final String physicalTenantId,
      final AuthorizationQuery query,
      final CamundaAuthentication authentication,
      final boolean authorizationsEnabled) {
    try {
      final var result =
          serviceRegistry
              .authorizationServices(physicalTenantId)
              .searchOwnAuthorizations(query, authentication);
      return ResponseEntity.ok(
          SearchQueryResponseMapper.toOwnAuthorizationSearchQueryResponse(
              result, authorizationsEnabled));
    } catch (final Exception e) {
      return mapErrorToResponse(e);
    }
  }

  /**
   * Resolves {@link TenantEntity} instances for the IDs carried on {@link
   * io.camunda.security.api.model.user.CamundaUserDTO#tenants()}. The CSL DTO holds tenant IDs only
   * — display names and other metadata were dropped to keep the CSL boundary free of OC's
   * search-domain entities — but the {@code /v2/authentication/me} response (per the OpenAPI
   * contract for {@code CamundaUserResult}) still includes those richer tenant objects, so the
   * controller re-enriches at the edge.
   *
   * <p>The lookup runs with {@link CamundaAuthentication#anonymous()} because tenant visibility for
   * the current user has already been decided by CSL when populating {@code
   * authenticatedTenantIds()}; here we are just fetching display metadata for IDs the caller is
   * already entitled to see.
   */
  private List<TenantEntity> resolveTenants(final List<String> tenantIds) {
    if (tenantIds == null || tenantIds.isEmpty()) {
      return List.of();
    }
    return serviceRegistry
        .tenantServices(
            PhysicalTenantIds
                .DEFAULT_PHYSICAL_TENANT_ID) // TODO replace with contextual physicalTenantId
        .search(
            TenantQuery.of(q -> q.filter(f -> f.tenantIds(tenantIds)).unlimited()),
            CamundaAuthentication.anonymous())
        .items();
  }
}
