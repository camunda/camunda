/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.pt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.authentication.config.WebSecurityConfig;
import io.camunda.authentication.config.spi.AdminUserPresenceAdapter;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.DefaultRole;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.security.core.port.out.AdminUserPresencePort;
import io.camunda.security.spring.CamundaSecurityConfiguration;
import io.camunda.security.spring.handler.AuthFailureHandlerConfiguration;
import io.camunda.security.spring.scope.ScopedSecurityChainConfiguration;
import io.camunda.security.spring.security.AdminUserCheckFilterConfiguration;
import io.camunda.security.spring.security.BaseSecurityConfiguration;
import io.camunda.security.spring.security.BasicAuthWebappSecurityConfiguration;
import io.camunda.security.spring.security.ScopedWebappSecurityChainBuilderConfiguration;
import io.camunda.security.spring.spi.AdminUserMissingHandlerPort;
import io.camunda.service.RoleServices;
import io.camunda.service.registry.DefaultServiceRegistry;
import io.camunda.spring.utils.PhysicalTenantContext;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Proves that {@code AdminUserCheckFilter} consults the request's PT's role store in BASIC mode: a
 * PT without an admin is redirected to the setup page, its own one when the request carries the PT
 * prefix; a PT with one (and the default tenant) passes through.
 */
class PhysicalTenantBasicAuthAdminSetupRedirectIT {

  private static final String ADMIN_ROLE_ID = DefaultRole.ADMIN.getId();
  private static final String PT_WITH_ADMIN = "ptwithadmin";
  private static final String PT_WITHOUT_ADMIN = "ptwithoutadmin";
  private static final String PT_WITHOUT_ADMIN_PREFIX = "/physical-tenants/" + PT_WITHOUT_ADMIN;

  private static final RoleServices PT_WITH_ADMIN_ROLE_SERVICES = mock(RoleServices.class);
  private static final RoleServices PT_WITHOUT_ADMIN_ROLE_SERVICES = mock(RoleServices.class);

  @BeforeAll
  static void setUpMocks() {
    when(PT_WITH_ADMIN_ROLE_SERVICES.hasMembers(
            eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class)))
        .thenReturn(true);
    when(PT_WITHOUT_ADMIN_ROLE_SERVICES.hasMembers(
            eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class)))
        .thenReturn(false);
  }

  @Test
  void shouldRedirectToSetupWhenPtHasNoAdmin() {
    buildRunner()
        .run(
            ctx -> {
              final var proxy = buildProxy(ctx);
              final var request = new MockHttpServletRequest("GET", "/operate/dashboard");
              PhysicalTenantContext.setPhysicalTenantId(request, PT_WITHOUT_ADMIN);
              final var response = new MockHttpServletResponse();

              RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
              try {
                proxy.doFilter(request, response, new MockFilterChain());
              } finally {
                RequestContextHolder.resetRequestAttributes();
              }

              assertThat(response.getStatus()).isEqualTo(302);
              assertThat(response.getRedirectedUrl()).endsWith("/admin/setup");
            });
  }

  @Test
  void shouldRedirectAdminDocumentToSetupWhenPtHasNoAdmin() {
    buildRunner()
        .run(
            ctx -> {
              final var proxy = buildProxy(ctx);
              final var request = new MockHttpServletRequest("GET", "/admin/users");
              PhysicalTenantContext.setPhysicalTenantId(request, PT_WITHOUT_ADMIN);
              final var response = new MockHttpServletResponse();

              RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
              try {
                proxy.doFilter(request, response, new MockFilterChain());
              } finally {
                RequestContextHolder.resetRequestAttributes();
              }

              assertThat(response.getStatus()).isEqualTo(302);
              assertThat(response.getRedirectedUrl()).endsWith("/admin/setup");
            });
  }

  @Test
  void shouldRedirectPrefixedRequestToSetupPageOfItsPt() {
    buildScopedRunner()
        .run(
            ctx -> {
              // given
              final var request = prefixedRequest("/operate/dashboard");
              final var response = new MockHttpServletResponse();

              // when
              doFilter(ctx, request, response, new MockFilterChain());

              // then
              assertThat(response.getStatus()).isEqualTo(302);
              assertThat(response.getRedirectedUrl())
                  .isEqualTo("/camunda" + PT_WITHOUT_ADMIN_PREFIX + "/admin/setup");
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"/admin/setup", "/login", "/assets/index-3f9a1c.js"})
  void shouldNotRedirectPrefixedSetupPageAndAssetsWhenPtHasNoAdmin(final String path) {
    buildScopedRunner()
        .run(
            ctx -> {
              // given
              final var request = prefixedRequest(path);
              final var response = new MockHttpServletResponse();
              final var downstream = new MockFilterChain();

              // when
              doFilter(ctx, request, response, downstream);

              // then — without the bypass the setup page would redirect to itself
              assertThat(response.getRedirectedUrl()).isNull();
              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(downstream.getRequest()).isNotNull();
            });
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/assets/index-3f9a1c.js",
        "/assets/index-3f9a1c.css",
        "/custom.css",
        "/favicon.ico"
      })
  void shouldNotRedirectSetupPageAssetsWhenPtHasNoAdmin(final String assetPath) {
    buildRunner()
        .run(
            ctx -> {
              // given
              final var proxy = buildProxy(ctx);
              final var request = new MockHttpServletRequest("GET", assetPath);
              request.setServletPath(assetPath);
              PhysicalTenantContext.setPhysicalTenantId(request, PT_WITHOUT_ADMIN);
              final var response = new MockHttpServletResponse();
              final var downstream = new MockFilterChain();

              // when
              RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
              try {
                proxy.doFilter(request, response, downstream);
              } finally {
                RequestContextHolder.resetRequestAttributes();
              }

              // then
              assertThat(response.getRedirectedUrl()).isNull();
              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(downstream.getRequest()).isNotNull();
            });
  }

  @Test
  void shouldNotRedirectWhenPtHasAdmin() {
    buildRunner()
        .run(
            ctx -> {
              final var proxy = buildProxy(ctx);
              final var request = new MockHttpServletRequest("GET", "/operate/dashboard");
              PhysicalTenantContext.setPhysicalTenantId(request, PT_WITH_ADMIN);
              final var response = new MockHttpServletResponse();
              final var downstream = new MockFilterChain();

              RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
              try {
                proxy.doFilter(request, response, downstream);
              } finally {
                RequestContextHolder.resetRequestAttributes();
              }

              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(downstream.getRequest()).isNotNull(); // request reached downstream
            });
  }

  @Test
  void shouldNotRedirectForDefaultTenantWhenAdminPresent() {
    buildRunner()
        .run(
            ctx -> {
              final var proxy = buildProxy(ctx);
              // No PT attribute → PhysicalTenantContext.current() falls back to "default".
              final var request = new MockHttpServletRequest("GET", "/operate/dashboard");
              final var response = new MockHttpServletResponse();
              final var downstream = new MockFilterChain();

              RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
              try {
                proxy.doFilter(request, response, downstream);
              } finally {
                RequestContextHolder.resetRequestAttributes();
              }

              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(downstream.getRequest()).isNotNull(); // request reached downstream
            });
  }

  private WebApplicationContextRunner buildRunner() {
    return new WebApplicationContextRunner()
        .withUserConfiguration(TestBeansConfig.class, OcPathsConfig.class)
        .withConfiguration(
            AutoConfigurations.of(
                CamundaSecurityConfiguration.class,
                BaseSecurityConfiguration.class,
                BasicAuthWebappSecurityConfiguration.class,
                AdminUserCheckFilterConfiguration.class,
                ScopedWebappSecurityChainBuilderConfiguration.class,
                AuthFailureHandlerConfiguration.class))
        .withPropertyValues("camunda.security.authentication.method=basic");
  }

  /** The runner with one webapp chain per physical tenant, as in production. */
  private WebApplicationContextRunner buildScopedRunner() {
    return buildRunner()
        .withUserConfiguration(PhysicalTenantSecurityConfiguration.class)
        .withConfiguration(AutoConfigurations.of(ScopedSecurityChainConfiguration.class))
        .withPropertyValues("camunda.physical-tenants." + PT_WITHOUT_ADMIN + ".name=Without admin");
  }

  private static MockHttpServletRequest prefixedRequest(final String path) {
    final var request =
        new MockHttpServletRequest("GET", "/camunda" + PT_WITHOUT_ADMIN_PREFIX + path);
    request.setContextPath("/camunda");
    request.setServletPath(PT_WITHOUT_ADMIN_PREFIX + path);
    PhysicalTenantContext.setPhysicalTenantId(request, PT_WITHOUT_ADMIN);
    return request;
  }

  private static void doFilter(
      final ApplicationContext ctx,
      final MockHttpServletRequest request,
      final MockHttpServletResponse response,
      final MockFilterChain downstream)
      throws Exception {
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    try {
      buildProxy(ctx).doFilter(request, response, downstream);
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  private static FilterChainProxy buildProxy(final ApplicationContext ctx) {
    final var chains =
        ctx.getBeanProvider(SecurityFilterChain.class).orderedStream().collect(Collectors.toList());
    return new FilterChainProxy(chains);
  }

  static class TestBeansConfig {

    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }

    @Bean
    AdminUserMissingHandlerPort adminUserMissingHandlerPort() {
      return new WebSecurityConfig().adminUserMissingHandlerPort();
    }

    @Bean
    AdminUserPresencePort adminUserPresencePort(final Environment environment) {
      return new AdminUserPresenceAdapter(
          DefaultServiceRegistry.of(
              b ->
                  b.roleServices("default", PT_WITH_ADMIN_ROLE_SERVICES)
                      .roleServices(PT_WITH_ADMIN, PT_WITH_ADMIN_ROLE_SERVICES)
                      .roleServices(PT_WITHOUT_ADMIN, PT_WITHOUT_ADMIN_ROLE_SERVICES)),
          new InitializationConfiguration(),
          environment);
    }

    @Bean
    UserDetailsService userDetailsService() {
      return new InMemoryUserDetailsManager();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
      return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
  }
}
