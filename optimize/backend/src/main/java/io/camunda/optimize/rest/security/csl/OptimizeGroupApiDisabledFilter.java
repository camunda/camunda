/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static io.camunda.optimize.rest.security.csl.OptimizeAdminAccessFilter.ADMIN_PATH;

import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.OidcGroupsClaimCondition;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Answers a request to the groups API with 403 and the reason when the groups come from an OIDC
 * groups claim, as the Orchestration Cluster does. The groups controller does not exist then, and
 * the plain 404 it would leave behind does not tell an admin why.
 */
@Component
@Conditional({CslAccessStoreCondition.class, OidcGroupsClaimCondition.class})
public final class OptimizeGroupApiDisabledFilter extends OncePerRequestFilter {

  static final String MESSAGE =
      "The groups API is disabled because groups come from the OIDC groups claim";
  private static final String GROUPS_PATH = ADMIN_PATH + "/groups";

  @Override
  protected boolean shouldNotFilter(final HttpServletRequest request) {
    final String path = request.getRequestURI().substring(request.getContextPath().length());
    return !(path.equals(GROUPS_PATH) || path.startsWith(GROUPS_PATH + "/"));
  }

  @Override
  protected void doFilterInternal(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final FilterChain filterChain)
      throws IOException {
    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
    response.setContentType(MediaType.TEXT_PLAIN_VALUE);
    response.getWriter().write(MESSAGE);
  }
}
