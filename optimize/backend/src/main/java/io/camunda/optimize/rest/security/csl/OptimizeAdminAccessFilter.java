/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;

import io.camunda.optimize.tomcat.OptimizeResourceConstants;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets a request to the access admin API through only when its principal holds ACCESS on the {@code
 * optimize-admin} component, user or client, session or bearer, decided by the same check port as
 * entry to Optimize. Holding ACCESS on {@code optimize} alone is not enough, and neither is the
 * seeded admin role's membership unless the role holds the grant.
 *
 * <p>Runs on the CSL chains, after authentication, only while the access store decides access.
 */
public final class OptimizeAdminAccessFilter extends OncePerRequestFilter {

  /** Path prefix of the access admin API, which this filter guards. */
  public static final String ADMIN_PATH = OptimizeResourceConstants.REST_API_PATH + "/admin";

  private static final Logger LOG = LoggerFactory.getLogger(OptimizeAdminAccessFilter.class);

  private static final RequiredAuthorization<Void> ADMIN_ACCESS =
      RequiredAuthorization.<Void>of(
              builder ->
                  builder
                      .resourceType(AuthorizationResourceType.COMPONENT)
                      .permissionType(PermissionType.ACCESS))
          .withResourceId(OPTIMIZE_ADMIN_COMPONENT);

  /**
   * Spring's path patterns decode each path segment before they match, as the request mapping does,
   * so an encoded path such as {@code /api/ad%6din/roles} cannot skip this filter.
   */
  private static final RequestMatcher ADMIN_PATHS =
      PathPatternRequestMatcher.withDefaults().matcher(ADMIN_PATH + "/**");

  private final CamundaAuthenticationProvider authenticationProvider;
  private final AuthorizationCheckPort authorizationCheckPort;

  public OptimizeAdminAccessFilter(
      final CamundaAuthenticationProvider authenticationProvider,
      final AuthorizationCheckPort authorizationCheckPort) {
    this.authenticationProvider = authenticationProvider;
    this.authorizationCheckPort = authorizationCheckPort;
  }

  @Override
  protected boolean shouldNotFilter(final HttpServletRequest request) {
    return !ADMIN_PATHS.matches(request);
  }

  @Override
  protected void doFilterInternal(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final FilterChain filterChain)
      throws ServletException, IOException {
    final CamundaAuthentication authentication = resolve();
    if (authentication == null || authentication.isAnonymous()) {
      response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    final var result = authorizationCheckPort.check(authentication, ADMIN_ACCESS);
    if (result.isLeft()) {
      LOG.debug("Denying admin request at {}: {}", request.getRequestURI(), result.leftValue());
      response.setStatus(HttpServletResponse.SC_FORBIDDEN);
      response.setContentType(MediaType.TEXT_PLAIN_VALUE);
      response.getWriter().write("User has no authorization to access the Optimize admin API.");
      return;
    }
    filterChain.doFilter(request, response);
  }

  private CamundaAuthentication resolve() {
    try {
      return authenticationProvider.getCamundaAuthentication();
    } catch (final RuntimeException e) {
      return null;
    }
  }
}
