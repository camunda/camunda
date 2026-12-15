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
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * Optimizes lookup of tenant-prefixed routes without changing registration. Unprefixed requests
 * keep their original handlers and resolve to the default tenant without a redirect.
 *
 * <p>Spring normally excludes paths with variables from its direct lookup index. Since the tenant
 * ID is a variable, even job activation would require scanning every mapping. Instead, group
 * candidates by API resource and path depth. For example, {@code /v2/jobs/123/completion} and
 * {@code /v2/jobs/456/failure} share one tenant-independent index entry. The number of entries
 * depends only on registered routes, never on tenant IDs or job keys.
 */
public class OptimizedPhysicalTenantRequestMappingHandlerMapping
    extends PhysicalTenantRequestMappingHandlerMapping {

  private static final String TENANT_API_PREFIX = PHYSICAL_TENANT_URI_PREFIX + "/v2/";

  @Override
  protected Set<String> getDirectPaths(final RequestMappingInfo mapping) {
    final var direct = new LinkedHashSet<>(super.getDirectPaths(mapping));
    if (getPatternParser() != null) {
      for (final var pattern : mapping.getPatternValues()) {
        if (pattern.startsWith(TENANT_API_PREFIX)) {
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
    if (!lookupPath.startsWith(PHYSICAL_TENANTS_PATH_SEGMENT)) {
      return lookupPath;
    }
    final int tenantEnd = lookupPath.indexOf('/', PHYSICAL_TENANTS_PATH_SEGMENT.length());
    if (tenantEnd <= PHYSICAL_TENANTS_PATH_SEGMENT.length()
        || !lookupPath.startsWith("/v2/", tenantEnd)) {
      return lookupPath;
    }

    // Spring stops scanning once a direct candidate matches. Keep literals and variables at
    // the same depth together so Spring still compares /jobs/activation with /jobs/{key}.
    final int start = tenantEnd + "/v2/".length();
    final int end = lookupPath.indexOf('/', start);
    if (end < 0) {
      return PHYSICAL_TENANT_URI_PREFIX + lookupPath.substring(tenantEnd);
    }
    int depth = 0;
    for (int i = end; i >= 0; i = lookupPath.indexOf('/', i + 1)) {
      depth++;
    }
    return TENANT_API_PREFIX + lookupPath.substring(start, end) + "/" + depth;
  }

  @Override
  protected void handleMatch(
      final RequestMappingInfo mapping, final String lookupPath, final HttpServletRequest request) {
    // Spring exposes the lookup key as PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE. Restore the
    // application-relative path so interceptors see the actual tenant ID, not the placeholder.
    super.handleMatch(
        mapping,
        lookupPath.startsWith(TENANT_API_PREFIX) ? initLookupPath(request) : lookupPath,
        request);
  }

  @Override
  protected @Nullable RequestMappingInfo getMatchingMapping(
      final RequestMappingInfo mapping, final HttpServletRequest request) {
    if (!ServletRequestPathUtils.hasParsedRequestPath(request)
        || !ServletRequestPathUtils.getParsedRequestPath(request)
            .pathWithinApplication()
            .value()
            .startsWith(PHYSICAL_TENANTS_PATH_SEGMENT)) {
      return super.getMatchingMapping(mapping, request);
    }
    // On an index miss Spring scans the registry, checking media types before paths. Reject
    // unrelated routes cheaply, but leave full matching and handler selection to Spring.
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
