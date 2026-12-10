/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;

import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.tomcat.OptimizeResourceConstants;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Lets a request to the access admin API through only when its principal holds ACCESS on the {@code
 * optimize-admin} component, user or client, session or bearer, decided by the same check port as
 * entry to Optimize. Holding ACCESS on {@code optimize} alone is not enough, and neither is the
 * seeded admin role's membership unless the role holds the grant.
 */
@Configuration
@Conditional(CslAccessStoreCondition.class)
public class OptimizeAdminAccessInterceptor implements HandlerInterceptor, WebMvcConfigurer {

  /** Path prefix of the access admin API, which this interceptor guards. */
  public static final String ADMIN_PATH = OptimizeResourceConstants.REST_API_PATH + "/admin";

  private static final Logger LOG = LoggerFactory.getLogger(OptimizeAdminAccessInterceptor.class);

  private static final RequiredAuthorization<Void> ADMIN_ACCESS =
      RequiredAuthorization.<Void>of(
              builder ->
                  builder
                      .resourceType(AuthorizationResourceType.COMPONENT)
                      .permissionType(PermissionType.ACCESS))
          .withResourceId(OPTIMIZE_ADMIN_COMPONENT);

  private final CamundaAuthenticationProvider authenticationProvider;
  private final AuthorizationCheckPort authorizationCheckPort;

  public OptimizeAdminAccessInterceptor(
      final CamundaAuthenticationProvider authenticationProvider,
      final AuthorizationCheckPort authorizationCheckPort) {
    this.authenticationProvider = authenticationProvider;
    this.authorizationCheckPort = authorizationCheckPort;
  }

  @Override
  public void addInterceptors(final InterceptorRegistry registry) {
    registry.addInterceptor(this).addPathPatterns(ADMIN_PATH + "/**");
  }

  @Override
  public boolean preHandle(
      final HttpServletRequest request, final HttpServletResponse response, final Object handler)
      throws Exception {
    final CamundaAuthentication authentication = resolve();
    if (authentication == null || authentication.isAnonymous()) {
      response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
      return false;
    }
    final var result = authorizationCheckPort.check(authentication, ADMIN_ACCESS);
    if (result.isLeft()) {
      LOG.debug("Denying admin request at {}: {}", request.getRequestURI(), result.leftValue());
      response.sendError(HttpServletResponse.SC_FORBIDDEN);
      return false;
    }
    return true;
  }

  private CamundaAuthentication resolve() {
    try {
      return authenticationProvider.getCamundaAuthentication();
    } catch (final RuntimeException e) {
      return null;
    }
  }
}
