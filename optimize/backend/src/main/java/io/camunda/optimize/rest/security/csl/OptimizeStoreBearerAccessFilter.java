/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces component access on a user's bearer request when Optimize's access store decides, with
 * the same check port as the web app, so the API and the web app grant access by the same rule. It
 * replaces {@link OptimizeBearerPermissionFilter}, which asks Management Identity for the {@code
 * write:*} permission.
 *
 * <p>An M2M client token always passes, authorized by the audience check of the chain, as with
 * Management Identity. During the warning period a client without ACCESS is logged once a day, so
 * its operator can grant it before access to the API is enforced. A token that cannot be classified
 * is treated as a user's.
 */
public final class OptimizeStoreBearerAccessFilter extends OncePerRequestFilter {

  /** ACCESS on the Optimize component, the requirement of every store access check. */
  static final RequiredAuthorization<Void> OPTIMIZE_ACCESS =
      RequiredAuthorization.<Void>of(
              builder ->
                  builder
                      .resourceType(AuthorizationResourceType.COMPONENT)
                      .permissionType(PermissionType.ACCESS))
          .withResourceId(OptimizeWebAppProviderAdapter.OPTIMIZE_WEB_APP);

  private static final Logger LOG = LoggerFactory.getLogger(OptimizeStoreBearerAccessFilter.class);

  private final CamundaAuthenticationProvider authenticationProvider;
  private final AuthorizationCheckPort authorizationCheckPort;
  private final Cache<String, Boolean> clientAccess =
      Caffeine.newBuilder().expireAfterWrite(Duration.ofHours(24)).maximumSize(10_000).build();

  public OptimizeStoreBearerAccessFilter(
      final CamundaAuthenticationProvider authenticationProvider,
      final AuthorizationCheckPort authorizationCheckPort) {
    this.authenticationProvider = authenticationProvider;
    this.authorizationCheckPort = authorizationCheckPort;
  }

  @Override
  protected void doFilterInternal(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final FilterChain filterChain)
      throws ServletException, IOException {
    if (!(SecurityContextHolder.getContext().getAuthentication()
        instanceof JwtAuthenticationToken)) {
      filterChain.doFilter(request, response);
      return;
    }

    final CamundaAuthentication authentication;
    try {
      authentication = authenticationProvider.getCamundaAuthentication();
    } catch (final RuntimeException e) {
      deny(request, response, "the token could not be resolved: " + e.getMessage());
      return;
    }
    if (authentication == null) {
      deny(request, response, "the token could not be resolved");
      return;
    }
    if (authentication.authenticatedClientId() != null) {
      warnWhenWithoutAccess(authentication);
      filterChain.doFilter(request, response);
      return;
    }

    final var access = authorizationCheckPort.check(authentication, OPTIMIZE_ACCESS);
    if (access.isLeft()) {
      deny(request, response, access.leftValue().toString());
      return;
    }
    filterChain.doFilter(request, response);
  }


  @SuppressWarnings("CheckReturnValue")
  private void warnWhenWithoutAccess(final CamundaAuthentication client) {
    final String clientId = client.authenticatedClientId();
    clientAccess.get(
        clientId,
        id -> {
          final boolean hasAccess = authorizationCheckPort.check(client, OPTIMIZE_ACCESS).isRight();
          if (!hasAccess) {
            LOG.warn(
                "Client '{}' has no ACCESS on the Optimize component. It is allowed during the"
                    + " warning period; grant it ACCESS before access to the API is enforced.",
                id);
          }
          return hasAccess;
        });
  }

  private static void deny(
      final HttpServletRequest request, final HttpServletResponse response, final String reason)
      throws IOException {
    // A denial is an expected client error, so it logs at DEBUG, as the sibling filters do.
    LOG.debug("Denying bearer request at {}: {}", request.getRequestURI(), reason);
    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
  }
}
