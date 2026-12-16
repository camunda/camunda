/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.mapper;

import static io.camunda.spring.utils.PhysicalTenantContext.PHYSICAL_TENANTS_PATH_SEGMENT;
import static io.camunda.spring.utils.PhysicalTenantContext.PHYSICAL_TENANT_URI_PREFIX;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

/**
 * Optimizes lookup of {@code /v2/} routes without changing registration. Unprefixed requests keep
 * their original handlers and resolve to the default tenant without a redirect.
 *
 * <p>Spring normally excludes paths with variables from its direct lookup index. The tenant ID
 * makes every tenant route dynamic, and unprefixed routes have their own variables, so they would
 * otherwise require scanning every mapping. Instead, group candidates by API resource and path
 * depth. For example, {@code /v2/jobs/123/completion} and {@code /v2/jobs/456/failure} share one
 * index entry, and their tenant-prefixed siblings share a tenant-independent entry under the tenant
 * prefix. The number of entries depends only on registered routes, never on tenant IDs or job keys.
 */
public class OptimizedPhysicalTenantRequestMappingHandlerMapping
    extends PhysicalTenantRequestMappingHandlerMapping {

  private static final String API_PREFIX = "/v2/";
  private static final String TENANT_API_PREFIX = PHYSICAL_TENANT_URI_PREFIX + API_PREFIX;

  @Override
  protected Set<String> getDirectPaths(final RequestMappingInfo mapping) {
    final var direct = new LinkedHashSet<>(super.getDirectPaths(mapping));
    if (getPatternParser() != null) {
      for (final var pattern : mapping.getPatternValues()) {
        if (pattern.startsWith(TENANT_API_PREFIX) || pattern.startsWith(API_PREFIX)) {
          direct.add(lookupKey(pattern));
        }
      }
    }
    return direct;
  }

  @Override
  protected @Nullable HandlerMethod lookupHandlerMethod(
      final String lookupPath, final HttpServletRequest request) throws Exception {
    return super.lookupHandlerMethod(lookupKey(lookupPath), request);
  }

  String lookupKey(final String lookupPath) {
    // Only the index key is shared across tenants. Spring matches candidates against the original
    // parsed request, including the actual tenant ID. An index miss falls back to normal matching.
    final boolean tenantPath = lookupPath.startsWith(PHYSICAL_TENANTS_PATH_SEGMENT);
    final int tenantEnd;
    final int start;
    if (tenantPath) {
      tenantEnd = lookupPath.indexOf('/', PHYSICAL_TENANTS_PATH_SEGMENT.length());
      if (tenantEnd <= PHYSICAL_TENANTS_PATH_SEGMENT.length()
          || !lookupPath.startsWith(API_PREFIX, tenantEnd)) {
        return lookupPath;
      }
      start = tenantEnd + API_PREFIX.length();
    } else if (lookupPath.startsWith(API_PREFIX)) {
      tenantEnd = 0;
      start = API_PREFIX.length();
    } else {
      return lookupPath;
    }

    // Spring stops scanning once a direct candidate matches. Keep literals and variables at
    // the same depth together so Spring still compares /jobs/activation with /jobs/{key}.
    final int end = lookupPath.indexOf('/', start);
    if (end < 0) {
      return tenantPath ? PHYSICAL_TENANT_URI_PREFIX + lookupPath.substring(tenantEnd) : lookupPath;
    }
    int depth = 0;
    for (int i = end; i >= 0; i = lookupPath.indexOf('/', i + 1)) {
      depth++;
    }
    final var prefix = tenantPath ? TENANT_API_PREFIX : API_PREFIX;
    return prefix + lookupPath.substring(start, end) + "/" + depth;
  }

  @Override
  protected void handleMatch(
      final RequestMappingInfo mapping, final String lookupPath, final HttpServletRequest request) {
    // Spring exposes the lookup key as PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE. Restore the
    // application-relative path so interceptors see the actual tenant ID, not the placeholder.
    super.handleMatch(
        mapping,
        lookupPath.startsWith(TENANT_API_PREFIX) || lookupPath.startsWith(API_PREFIX)
            ? initLookupPath(request)
            : lookupPath,
        request);
  }

  @Override
  protected @Nullable RequestMappingInfo getMatchingMapping(
      final RequestMappingInfo mapping, final HttpServletRequest request) {
    // On an index miss Spring scans the registry, checking media types before paths. Reject
    // unrelated routes cheaply for every request, not only tenant-prefixed ones, since
    // unprefixed dynamic routes (e.g. /v2/jobs/{key}/completion) also fall back to a scan.
    if (mapping.getMethodsCondition().getMatchingCondition(request) == null) {
      return null;
    }
    final var paths = mapping.getPathPatternsCondition();
    if (paths != null && paths.getMatchingCondition(request) == null) {
      return null;
    }
    return super.getMatchingMapping(mapping, request);
  }
}
