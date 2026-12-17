/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.spring.utils.PhysicalTenantContext;
import io.camunda.zeebe.gateway.rest.RestTest;
import io.camunda.zeebe.gateway.rest.annotation.PhysicalTenantId;
import io.camunda.zeebe.gateway.rest.config.PhysicalTenantWebMvcConfig;
import io.camunda.zeebe.gateway.rest.controller.CamundaRestController;
import io.camunda.zeebe.gateway.rest.controller.PhysicalTenantFilter;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPatternParser;

@WebMvcTest(useDefaultFilters = false)
@Import({
  PhysicalTenantWebMvcConfig.class,
  PhysicalTenantFilter.class,
  PhysicalTenantPathPatternMatchingTest.TestController.class,
  PhysicalTenantPathPatternMatchingTest.PlainWebappController.class
})
class PhysicalTenantPathPatternMatchingTest extends RestTest {

  @MockitoBean private CamundaAuthenticationProvider authenticationProvider;

  @Autowired private RequestMappingHandlerMapping requestMappingHandlerMapping;

  @Test
  void shouldUseOptimizedTenantLookup() {
    assertThat(requestMappingHandlerMapping)
        .isInstanceOf(OptimizedPhysicalTenantRequestMappingHandlerMapping.class);
  }

  @Test
  @SuppressWarnings("DataFlowIssue")
  void requestMappingHandlerMappingMustUsePathPatternParser() {
    assertThat(requestMappingHandlerMapping.getPatternParser())
        .as(
            "Spring MVC must be configured with PathPatternParser. "
                + "AntPathMatcher leaves RequestMappingInfo#getPathPatternsCondition() null, "
                + "so PhysicalTenantRequestMappingHandlerMapping would silently skip registering "
                + "the /physical-tenants/{id}/v2/... sibling routes.")
        .isInstanceOf(PathPatternParser.class);
  }

  @Test
  void shouldKeepActualTenantPathAndVariablesAcrossLookups() throws Exception {
    for (final var tenant : new String[] {"default", "new-tenant", "another-tenant"}) {
      // given
      final var path = "/physical-tenants/" + tenant + "/v2/widgets";
      final var request = new MockHttpServletRequest("GET", "/context" + path);
      request.setContextPath("/context");
      ServletRequestPathUtils.parseAndCache(request);

      // when
      final var handler = requestMappingHandlerMapping.getHandler(request);

      // then
      assertThat(handler).isNotNull();
      assertThat(request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE))
          .isEqualTo(path);
      assertThat(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE))
          .isEqualTo(Map.of(PhysicalTenantContext.PATH_VARIABLE_PHYSICAL_TENANT_ID, tenant));
    }
  }

  @Test
  void shouldPreferLiteralRouteOverVariableInSameLookupBucket() {
    // given
    final var path = "/physical-tenants/alpha/v2/current-tenant/";

    // when / then
    assertCurrentTenant(path + "42", "alpha");
    assertCurrentTenant(path + "summary", "literal");
    assertCurrentTenant(path + "43", "alpha");
  }

  @Test
  void shouldResolveTenantFromEachRequestAcrossSharedLookupsAndFallbacks() {
    // given
    final var path = "/v2/current-tenant";

    // when / then
    assertCurrentTenant("/physical-tenants/alpha" + path, "alpha");
    assertCurrentTenant("/physical-tenants/beta" + path, "beta");
    assertCurrentTenant(path, "default");
    assertCurrentTenant("/physical-tenants/alpha" + path + "/42", "alpha");
    assertCurrentTenant("/physical-tenants/default" + path, "default");
    assertCurrentTenant("/physical-tenants/beta" + path, "beta");
    assertCurrentTenant(path, "default");
  }

  private void assertCurrentTenant(final String path, final String expected) {
    webClient
        .get()
        .uri(path)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody(String.class)
        .isEqualTo(expected);
  }

  @Test
  void bothOriginalAndTenantPrefixedRouteShouldResolve() {
    // original route stays reachable
    webClient
        .get()
        .uri("/v2/widgets")
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody(String.class)
        .isEqualTo("ok");

    // tenant-prefixed sibling resolves to the same controller method
    webClient
        .get()
        .uri("/physical-tenants/default/v2/widgets")
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody(String.class)
        .isEqualTo("ok");
  }

  @Test
  void shouldPreserveMethodAndMediaTypeChecksOnTenantPaths() {
    // given
    final var path = "/physical-tenants/default/v2/widgets/42";

    // when / then
    webClient
        .post()
        .uri(path)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("{}")
        .exchange()
        .expectStatus()
        .isOk();
    webClient.get().uri(path).exchange().expectStatus().isEqualTo(405);
    webClient
        .post()
        .uri(path)
        .contentType(MediaType.TEXT_PLAIN)
        .bodyValue("{}")
        .exchange()
        .expectStatus()
        .isEqualTo(415);
    webClient
        .post()
        .uri(path)
        .contentType(MediaType.APPLICATION_JSON)
        .accept(MediaType.APPLICATION_XML)
        .bodyValue("{}")
        .exchange()
        .expectStatus()
        .isEqualTo(406);
  }

  @Test
  void oldTenantInfixPathShouldNotResolve() {
    // /v2/physical-tenants/{id}/... is no longer registered
    webClient
        .get()
        .uri("/v2/physical-tenants/default/widgets")
        .exchange()
        .expectStatus()
        .isNotFound();
  }

  @Test
  void shouldPrefixPlainWebappControllerRoot() {
    webClient.get().uri("/physical-tenants/default/operate").exchange().expectStatus().isOk();
  }

  @Test
  void shouldServeWebappAssetUnderPhysicalTenantPrefix() {
    // backed by src/test/resources/META-INF/resources/operate/assets/test-asset.js — proves the
    // resolver strips the leading {tenant}/{webapp}/assets segments injected by the '*' wildcard
    webClient
        .get()
        .uri("/physical-tenants/default/operate/assets/test-asset.js")
        .exchange()
        .expectStatus()
        .isOk();
  }

  @Test
  void shouldServeWebappFaviconUnderPhysicalTenantPrefix() {
    // backed by src/test/resources/META-INF/resources/operate/favicon.ico
    webClient
        .get()
        .uri("/physical-tenants/default/operate/favicon.ico")
        .exchange()
        .expectStatus()
        .isOk();
  }

  @Test
  void shouldNotServeUnknownWebappAssetUnderPhysicalTenantPrefix() {
    webClient
        .get()
        .uri("/physical-tenants/default/operate/assets/does-not-exist.js")
        .exchange()
        .expectStatus()
        .isNotFound();
  }

  @CamundaRestController
  static class TestController {
    @PostMapping(
        path = {"/v2/gadgets/{id}", "/v2/widgets/{id}"},
        consumes = "application/json",
        produces = "application/json")
    public String updateWidget() {
      return "{}";
    }

    @GetMapping({"/v2/current-tenant", "/v2/current-tenant/{key}"})
    public String currentTenant(@PhysicalTenantId final String tenantId) {
      return tenantId;
    }

    @GetMapping("/v2/current-tenant/summary")
    public String summary() {
      return "literal";
    }

    @GetMapping("/v2/widgets")
    public String widgets() {
      return "ok";
    }
  }

  // Mirrors the dist webapp index controllers: a plain @Controller (NOT @CamundaRestController)
  // mapping a webapp root. Verifies such a controller still gets a PT-prefixed sibling.
  @Controller
  static class PlainWebappController {
    @GetMapping("/operate")
    @ResponseBody
    public String operate() {
      return "ok";
    }
  }
}
