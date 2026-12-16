/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo.BuilderConfiguration;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPatternParser;

class OptimizedPhysicalTenantRequestMappingHandlerMappingTest {
  private final OptimizedPhysicalTenantRequestMappingHandlerMapping mapping =
      new OptimizedPhysicalTenantRequestMappingHandlerMapping();

  @Test
  void shouldIndexTenantApiPathsByResourceAndDepth() {
    // given
    final var routes =
        mapping.withPhysicalTenantPrefix(
            info(
                "/v2/jobs/activation",
                "/v2/jobs/{key}",
                "/v2/jobs/{key}/completion",
                "/v2/jobs/{key}/failure",
                "/v2/process-instances",
                "/v2/messages",
                "/v2/process-instances/{key}",
                "/operate"));

    // when
    final var keys = mapping.getDirectPaths(routes);

    // then
    assertThat(keys)
        .containsExactlyInAnyOrder(
            mapping.lookupKey("/physical-tenants/first/v2/jobs/activation"),
            mapping.lookupKey("/physical-tenants/new/v2/jobs/123/completion"),
            mapping.lookupKey("/physical-tenants/new/v2/process-instances"),
            mapping.lookupKey("/physical-tenants/first/v2/messages"),
            mapping.lookupKey("/physical-tenants/new/v2/process-instances/456"));
    assertThat(mapping.lookupKey("/physical-tenants/first/v2/jobs/789/failure"))
        .isEqualTo(mapping.lookupKey("/physical-tenants/new/v2/jobs/123/completion"));
    assertThat(mapping.lookupKey("/v2/jobs/activation")).isEqualTo("/v2/jobs/1");
    assertThat(mapping.lookupKey("/v2/jobs/123/completion"))
        .isEqualTo(mapping.lookupKey("/v2/jobs/456/failure"));
    assertThat(mapping.lookupKey("/v2/jobs")).isEqualTo("/v2/jobs");
    assertThat(mapping.lookupKey("/physical-tenants/first/operate"))
        .isEqualTo("/physical-tenants/first/operate");
    assertThat(mapping.lookupKey("/physical-tenants//v2/jobs/activation"))
        .isEqualTo("/physical-tenants//v2/jobs/activation");
  }

  @Test
  void shouldIndexUnprefixedApiPathsByResourceAndDepth() {
    // given
    final var routes =
        info(
            "/v2/jobs/activation",
            "/v2/jobs/{key}",
            "/v2/jobs/{key}/completion",
            "/v2/jobs/{key}/failure",
            "/v2/process-instances",
            "/v2/messages",
            "/v2/process-instances/{key}",
            "/operate");

    // when
    final var keys = mapping.getDirectPaths(routes);

    // then
    assertThat(keys)
        .contains(
            mapping.lookupKey("/v2/jobs/activation"),
            mapping.lookupKey("/v2/jobs/123"),
            mapping.lookupKey("/v2/jobs/123/completion"),
            mapping.lookupKey("/v2/jobs/123/failure"),
            mapping.lookupKey("/v2/process-instances"),
            mapping.lookupKey("/v2/messages"),
            mapping.lookupKey("/v2/process-instances/456"));
    assertThat(mapping.lookupKey("/v2/jobs/activation"))
        .isEqualTo(mapping.lookupKey("/v2/jobs/123"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/physical-tenants/alpha/v2/jobs/42/completion",
        "/physical-tenants/beta/v2/jobs/987/failure"
      })
  void shouldOnlyEvaluateCandidatesForRequestedResourceAndDepth(final String path)
      throws Exception {
    // given
    final var candidates = new ArrayList<RequestMappingInfo>();
    final var countingMapping =
        new OptimizedPhysicalTenantRequestMappingHandlerMapping() {
          @Override
          protected @Nullable RequestMappingInfo getMatchingMapping(
              final RequestMappingInfo candidate, final HttpServletRequest request) {
            candidates.add(candidate);
            return super.getMatchingMapping(candidate, request);
          }
        };
    final var completion = mapping.withPhysicalTenantPrefix(info("/v2/jobs/{key}/completion"));
    final var failure = mapping.withPhysicalTenantPrefix(info("/v2/jobs/{key}/failure"));
    final var statistics = mapping.withPhysicalTenantPrefix(info("/v2/jobs/statistics/global"));
    final var handler = getClass().getDeclaredMethod("handleJob");
    for (final var route :
        List.of(
            completion,
            failure,
            statistics,
            mapping.withPhysicalTenantPrefix(info("/v2/jobs/activation")),
            mapping.withPhysicalTenantPrefix(info("/v2/process-instances/{key}/cancellation")),
            info("/v2/jobs/{key}/completion"))) {
      countingMapping.registerMapping(route, this, handler);
    }
    final var request = new MockHttpServletRequest("POST", path);
    ServletRequestPathUtils.parseAndCache(request);

    // when
    final var result = countingMapping.getHandler(request);

    // then
    assertThat(result).isNotNull();
    assertThat(candidates).containsExactlyInAnyOrder(completion, failure, statistics);
    assertThat(request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE))
        .isEqualTo(path);
  }

  @Test
  void shouldOnlyEvaluateUnprefixedCandidatesForRequestedResourceAndDepth() throws Exception {
    // given
    final var candidates = new ArrayList<RequestMappingInfo>();
    final var countingMapping =
        new OptimizedPhysicalTenantRequestMappingHandlerMapping() {
          @Override
          protected @Nullable RequestMappingInfo getMatchingMapping(
              final RequestMappingInfo candidate, final HttpServletRequest request) {
            candidates.add(candidate);
            return super.getMatchingMapping(candidate, request);
          }
        };
    final var completion = info("/v2/jobs/{key}/completion");
    final var failure = info("/v2/jobs/{key}/failure");
    final var statistics = info("/v2/jobs/statistics/global");
    final var handler = getClass().getDeclaredMethod("handleJob");
    for (final var route :
        List.of(
            completion,
            failure,
            statistics,
            info("/v2/jobs/activation"),
            info("/v2/process-instances/{key}/cancellation"))) {
      countingMapping.registerMapping(route, this, handler);
    }
    final var path = "/v2/jobs/42/completion";
    final var request = new MockHttpServletRequest("POST", path);
    ServletRequestPathUtils.parseAndCache(request);

    // when
    final var result = countingMapping.getHandler(request);

    // then
    assertThat(result).isNotNull();
    // The request bucket is /v2/jobs/2: same resource and depth. /v2/jobs/activation
    // has depth 1 and /v2/process-instances/... a different resource, so neither is
    // evaluated.
    assertThat(countingMapping.lookupKey(path)).isEqualTo("/v2/jobs/2");
    assertThat(candidates).containsExactlyInAnyOrder(completion, failure, statistics);
    assertThat(request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE))
        .isEqualTo(path);
  }

  public void handleJob() {}

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/physical-tenants/acme/v2/jobs/activation",
        "/v2/jobs/activation",
        "/physical-tenants/acme/v2/jobs/42/completion",
        "/v2/jobs/42/completion"
      })
  void shouldSkipContentNegotiationForUnrelatedRoutes(final String path) {
    // given
    final var request = spy(new MockHttpServletRequest("POST", path));
    request.setContentType("application/json");
    ServletRequestPathUtils.parseAndCache(request);
    final var unrelated =
        mapping.withPhysicalTenantPrefix(
            info("/v2/messages", "/v2/signals").mutate().consumes("application/json").build());

    // when
    final var match = mapping.getMatchingMapping(unrelated, request);

    // then
    assertThat(match).isNull();
    verify(request, never()).getContentType();
  }

  private static RequestMappingInfo info(final String... patterns) {
    return RequestMappingInfo.paths(patterns).options(builderConfiguration()).build();
  }

  private static BuilderConfiguration builderConfiguration() {
    final BuilderConfiguration cfg = new BuilderConfiguration();
    cfg.setPatternParser(new PathPatternParser());
    return cfg;
  }
}
