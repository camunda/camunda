/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.spring.utils.PhysicalTenantContext;
import io.camunda.zeebe.gateway.rest.controller.PhysicalTenantFilter;
import io.camunda.zeebe.gateway.rest.controller.ProductionControllers;
import jakarta.servlet.ServletException;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PhysicalTenantLookupEquivalenceTest {
  private final GenericApplicationContext context = new GenericApplicationContext();
  private final PhysicalTenantRequestMappingHandlerMapping original =
      new PhysicalTenantRequestMappingHandlerMapping();
  private final OptimizedPhysicalTenantRequestMappingHandlerMapping optimized =
      new OptimizedPhysicalTenantRequestMappingHandlerMapping();

  @BeforeAll
  void registerRoutes() {
    ProductionControllers.registerForLookup(context);
    context.registerBean(PhysicalTenantRequestMappingHandlerMapping.class, () -> original);
    context.registerBean(
        OptimizedPhysicalTenantRequestMappingHandlerMapping.class, () -> optimized);
    context.refresh();
    assertThat(optimized.getHandlerMethods())
        .isNotEmpty()
        .containsExactlyInAnyOrderEntriesOf(original.getHandlerMethods());
  }

  @AfterAll
  void closeContext() {
    context.close();
  }

  Stream<Arguments> routes() {
    return original.getHandlerMethods().entrySet().stream()
        .flatMap(
            entry ->
                entry.getKey().getPatternValues().stream()
                    .map(pattern -> Arguments.of(pattern, entry.getKey(), entry.getValue())));
  }

  @ParameterizedTest(name = "{0} — {1}")
  @MethodSource("routes")
  void shouldMatchSpringForEveryRegisteredPattern(
      final String pattern, final RequestMappingInfo route, final HandlerMethod handler)
      throws Exception {
    // given
    final var path =
        pattern
            .replace(
                PhysicalTenantContext.PHYSICAL_TENANT_URI_PREFIX, "/physical-tenants/new-tenant")
            .replaceAll("\\{[^}]+}", "42");
    final var consumes = route.getConsumesCondition().getConsumableMediaTypes();
    final var produces = route.getProducesCondition().getProducibleMediaTypes();
    final var methods = route.getMethodsCondition().getMethods();

    // when / then
    for (final var method : RequestMethod.values()) {
      // A literal path can also match a variable route with a different HTTP method.
      assertEquivalent(path, new Variant(method, null, "*/*"));
    }
    for (final var method : methods.isEmpty() ? Set.of(RequestMethod.GET) : methods) {
      for (final var contentType :
          consumes.isEmpty() ? Set.of(MediaType.APPLICATION_JSON) : consumes) {
        for (final var accept : produces.isEmpty() ? Set.of(MediaType.ALL) : produces) {
          final var variant = new Variant(method, contentType.toString(), accept.toString());
          // Two identical misses would otherwise pass without exercising the intended handler.
          assertThat(assertEquivalent(path, variant).result())
              .as("%s %s", path, variant)
              .isEqualTo(handler.getMethod());
        }
        assertEquivalent(
            path, new Variant(method, contentType.toString(), "application/x-unsupported"));
      }
      assertEquivalent(path, new Variant(method, "application/x-unsupported", "*/*"));
    }
  }

  @Test
  void shouldMatchSpringWhenNoRouteExists() throws Exception {
    // given
    final var path = "/physical-tenants/new-tenant/v2/nonexistent-route";
    // when / then
    assertEquivalent(path, new Variant(RequestMethod.GET, null, "*/*"));
  }

  @Test
  void shouldOnlyIndexApiRoutesWithFixedResourceAndDepth() {
    // given
    final var apiPrefix = "/v2/";
    final var tenantApiPrefix = PhysicalTenantContext.PHYSICAL_TENANT_URI_PREFIX + apiPrefix;
    final var patterns =
        original.getHandlerMethods().keySet().stream()
            .flatMap(mapping -> mapping.getPatternValues().stream())
            .filter(pattern -> pattern.startsWith(tenantApiPrefix) || pattern.startsWith(apiPrefix))
            .toList();

    // then
    assertThat(patterns).isNotEmpty();
    assertThat(patterns)
        .allSatisfy(
            pattern -> {
              final var prefix = pattern.startsWith(tenantApiPrefix) ? tenantApiPrefix : apiPrefix;
              final var suffix = pattern.substring(prefix.length());
              final var resourceEnd = suffix.indexOf('/');
              final var resource = resourceEnd < 0 ? suffix : suffix.substring(0, resourceEnd);
              assertThat(resource)
                  .as(
                      "lookupKey groups API routes by the first /v2/ segment, so it must be a "
                          + "literal resource: %s",
                      pattern)
                  .isNotBlank()
                  .doesNotContain("{", "}", "*", "?");
              assertThat(suffix)
                  .as(
                      "lookupKey groups API routes by fixed path depth, so the pattern must "
                          + "not use wildcards: %s",
                      pattern)
                  .doesNotContain("*");
            });
  }

  private Outcome assertEquivalent(final String path, final Variant variant) throws Exception {
    final var expected = resolve(original, path, variant);
    final var actual = resolve(optimized, path, variant);
    assertThat(actual).as("%s %s", path, variant).isEqualTo(expected);
    return actual;
  }

  private static Outcome resolve(
      final RequestMappingHandlerMapping mapping, final String path, final Variant variant)
      throws Exception {
    final var request = new MockHttpServletRequest(variant.method().name(), "/ctx" + path);
    request.setContextPath("/ctx");
    request.addHeader("Accept", variant.accept());
    if (variant.contentType() != null) {
      request.setContentType(variant.contentType());
      request.setContent(new byte[] {'{', '}'});
    }
    new PhysicalTenantFilter().doFilter(request, new MockHttpServletResponse(), (req, res) -> {});
    ServletRequestPathUtils.parseAndCache(request);
    final Object result;
    try {
      final var chain = mapping.getHandler(request);
      result = chain == null ? "no handler" : ((HandlerMethod) chain.getHandler()).getMethod();
    } catch (final ServletException error) {
      if (error instanceof final ErrorResponse response) {
        return outcome(
            request, List.of(error.getClass(), response.getStatusCode(), response.getHeaders()));
      }
      throw error;
    }
    return outcome(request, result);
  }

  private static Outcome outcome(final MockHttpServletRequest request, final Object result) {
    return new Outcome(
        result,
        PhysicalTenantContext.getPhysicalTenantId(request),
        request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
        request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE),
        request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE),
        request.getAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE));
  }

  private record Variant(RequestMethod method, @Nullable String contentType, String accept) {}

  private record Outcome(
      Object result,
      @Nullable String tenant,
      @Nullable Object pattern,
      @Nullable Object path,
      @Nullable Object variables,
      @Nullable Object mediaTypes) {}
}
