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

import io.camunda.spring.utils.PhysicalTenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo.BuilderConfiguration;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPatternParser;

class OptimizedPhysicalTenantRequestMappingHandlerMappingTest {
  private final OptimizedPhysicalTenantRequestMappingHandlerMapping mapping =
      new OptimizedPhysicalTenantRequestMappingHandlerMapping();

  @Test
  void shouldShareOneDirectLookupKeyOnlyForStaticTenantApiPaths() {
    // given
    final var routes =
        mapping.withPhysicalTenantPrefix(
            info("/v2/jobs/activation", "/v2/jobs/{key}/completion", "/operate"));

    // when
    final var keys = mapping.getDirectPaths(routes);

    // then
    assertThat(keys)
        .containsExactly(PhysicalTenantContext.PHYSICAL_TENANT_URI_PREFIX + "/v2/jobs/activation");
    assertThat(keys)
        .contains(
            mapping.lookupKey("/physical-tenants/first/v2/jobs/activation"),
            mapping.lookupKey("/physical-tenants/new/v2/jobs/activation"));
    assertThat(mapping.lookupKey("/v2/jobs/activation")).isEqualTo("/v2/jobs/activation");
    assertThat(mapping.lookupKey("/physical-tenants/first/operate"))
        .isEqualTo("/physical-tenants/first/operate");
    assertThat(mapping.lookupKey("/physical-tenants//v2/jobs/activation"))
        .isEqualTo("/physical-tenants//v2/jobs/activation");
  }

  @Test
  void shouldSkipContentNegotiationForUnrelatedTenantRoutes() {
    // given
    final var request =
        spy(new MockHttpServletRequest("POST", "/physical-tenants/acme/v2/jobs/activation"));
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
