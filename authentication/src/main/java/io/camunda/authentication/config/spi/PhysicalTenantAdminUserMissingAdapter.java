/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config.spi;

import static io.camunda.spring.utils.PhysicalTenantContext.PHYSICAL_TENANTS_PATH_SEGMENT;

import io.camunda.security.spring.spi.AdminUserMissingHandlerPort;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Redirects to the setup page of the tenant the request addresses: {@code
 * /physical-tenants/<id>/admin/setup} for a tenant-prefixed request, {@code /admin/setup}
 * otherwise. CSL's default handler always redirects to the latter, whose form creates the admin of
 * the default tenant.
 */
public final class PhysicalTenantAdminUserMissingAdapter implements AdminUserMissingHandlerPort {

  static final String SETUP_PATH = "/admin/setup";

  @Override
  public void handle(final HttpServletRequest request, final HttpServletResponse response)
      throws IOException {
    final var contextPath = request.getContextPath();
    final var path = request.getRequestURI().substring(contextPath.length());
    response.sendRedirect(contextPath + tenantPrefix(path) + SETUP_PATH);
  }

  private static String tenantPrefix(final String path) {
    if (!path.startsWith(PHYSICAL_TENANTS_PATH_SEGMENT)) {
      return "";
    }
    final int tenantEnd = path.indexOf('/', PHYSICAL_TENANTS_PATH_SEGMENT.length());
    return tenantEnd < 0 ? path : path.substring(0, tenantEnd);
  }
}
