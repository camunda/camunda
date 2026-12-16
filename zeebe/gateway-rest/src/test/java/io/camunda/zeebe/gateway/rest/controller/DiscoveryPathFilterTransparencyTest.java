/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.spring.utils.PhysicalTenantContext;
import io.camunda.zeebe.gateway.rest.config.ApiFiltersConfiguration;
import jakarta.servlet.Filter;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The CSL discovery endpoint {@code /.well-known/camunda-auth} is served by a CSL security chain
 * that needs the request exactly as it arrives. The servlet filters that {@link
 * ApiFiltersConfiguration} registers run in front of it or behind it, so none of them may answer,
 * redirect or rewrite a discovery request, at the root, below a physical tenant or below a servlet
 * context path.
 *
 * <p>Scope: the filters of {@link ApiFiltersConfiguration}. Of the filters in {@code dist}, the MCP
 * content caching filter acts on MCP paths only, and the REST API composite filter has the lowest
 * precedence, so it runs after the security chains and never sees a request that CSL answers. The
 * {@code disable*ApiFilter} filters match {@code /v2/...} paths only, so their setup here does not
 * matter for the discovery path.
 */
class DiscoveryPathFilterTransparencyTest {

  private static final String DISCOVERY = "/.well-known/camunda-auth";

  static Stream<Arguments> filtersAndPaths() {
    final var configuration = new ApiFiltersConfiguration();
    final var objectMapper = new ObjectMapper();
    final List<FilterRegistrationBean<? extends Filter>> registrations =
        List.of(
            configuration.physicalTenantFilter(),
            configuration.physicalTenantStatusScopeFilter(),
            configuration.physicalTenantSwaggerFilter(),
            configuration.disableGroupApiFilter(objectMapper, new MockEnvironment()),
            configuration.disableUserApiFilter(objectMapper),
            configuration.disableMultiTenancyApiFilter(objectMapper));
    final var requests =
        List.of(
            new String[] {"", DISCOVERY},
            new String[] {"", "/physical-tenants/default" + DISCOVERY},
            new String[] {"", "/physical-tenants/tenanta" + DISCOVERY},
            new String[] {"", "/physical-tenants/unknown" + DISCOVERY},
            new String[] {"/orchestration", DISCOVERY},
            new String[] {"/orchestration", "/physical-tenants/tenanta" + DISCOVERY});
    return registrations.stream()
        .flatMap(
            registration ->
                requests.stream()
                    .map(
                        request ->
                            Arguments.of(
                                Named.of(
                                    registration.getFilter().getClass().getSimpleName(),
                                    registration.getFilter()),
                                request[0],
                                request[1])));
  }

  @ParameterizedTest(name = "{0} for {1}{2}")
  @MethodSource("filtersAndPaths")
  void shouldPassTheDiscoveryRequestOnUntouched(
      final Filter filter, final String contextPath, final String path) throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", contextPath + path);
    request.setContextPath(contextPath);
    request.setServletPath(path);
    final var response = new MockHttpServletResponse();
    final var chain = new MockFilterChain();
    // the tenant is stamped before the other filters run, as in the servlet chain of the cluster
    new PhysicalTenantFilter()
        .doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

    // when
    filter.doFilter(request, response, chain);

    // then the next filter gets the same request and the filter has written nothing
    assertThat(chain.getRequest()).isSameAs(request);
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getContentAsString()).isEmpty();
    assertThat(response.isCommitted()).isFalse();
  }

  @ParameterizedTest(name = "tenant id of {0}")
  @MethodSource("tenantPaths")
  void shouldStampTheTenantOfTheDiscoveryPathForTheSecurityChain(
      final String path, final String expectedTenantId) throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", path);
    final var response = new MockHttpServletResponse();

    // when
    new PhysicalTenantFilter().doFilter(request, response, new MockFilterChain());

    // then
    assertThat(PhysicalTenantContext.getPhysicalTenantId(request)).isEqualTo(expectedTenantId);
  }

  static Stream<Arguments> tenantPaths() {
    return Stream.of(
        Arguments.of("/physical-tenants/tenanta" + DISCOVERY, "tenanta"),
        Arguments.of("/physical-tenants/default" + DISCOVERY, "default"),
        Arguments.of(DISCOVERY, null));
  }
}
