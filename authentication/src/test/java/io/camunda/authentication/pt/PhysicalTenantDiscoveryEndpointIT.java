/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.pt;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.security.spring.CamundaSecurityConfiguration;
import io.camunda.security.spring.handler.AuthFailureHandlerConfiguration;
import io.camunda.security.spring.scope.ScopedSecurityChainConfiguration;
import io.camunda.security.spring.security.BaseSecurityConfiguration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * The CSL public client discovery endpoint ({@code /.well-known/camunda-auth}) as the Orchestration
 * Cluster assembles it: the real scoped chains, the physical tenant scope provider and the property
 * merge of {@code PhysicalTenantAuthConfigurations}. The cluster adds no path and no code for the
 * endpoint, so each case shows that CSL's chain serves what the cluster's configuration says.
 *
 * <p>Every request goes through all security chains of the context, so a cluster chain that claimed
 * the path first would show as a wrong document or a wrong status.
 */
class PhysicalTenantDiscoveryEndpointIT {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String DOCUMENT = "/.well-known/camunda-auth";
  private static final String CONTEXT_PATH = "/orchestration";

  /** The root OIDC slot: a public client that is advertised. */
  private static final String[] ROOT_ADVERTISED = {
    "camunda.security.authentication.method=oidc",
    "camunda.security.authentication.oidc.type=public",
    "camunda.security.authentication.oidc.advertise=true",
    "camunda.security.authentication.oidc.client-id=root-client",
    "camunda.security.authentication.oidc.issuer-uri=https://root.example.com",
    "camunda.security.authentication.oidc.authorization-uri=https://root.example.com/auth",
    "camunda.security.authentication.oidc.token-uri=https://root.example.com/token",
    "camunda.security.authentication.oidc.jwk-set-uri=https://root.example.com/jwks",
    "camunda.security.authentication.oidc.redirect-uri={baseUrl}/sso-callback",
  };

  /**
   * A tenant with its own named registration, advertised. As startup validation demands, the
   * non-default tenant selects its providers with {@code providers.assigned}.
   */
  private static final String[] TENANT_ADVERTISED = {
    "camunda.physical-tenants.tenanta.security.authentication.providers.assigned[0]=cli",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.type=public",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.advertise=true",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.client-id=tenanta-client",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.issuer-uri=https://tenanta.example.com",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.authorization-uri=https://tenanta.example.com/auth",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.token-uri=https://tenanta.example.com/token",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.jwk-set-uri=https://tenanta.example.com/jwks",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.redirect-uri={baseUrl}/sso-callback",
    "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.scope=openid offline_access",
  };

  @Test
  void shouldServeTheDocumentOfThePrimaryConfigurationAtTheRoot() {
    runnerWith(ROOT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var response = get(ctx, "", DOCUMENT);

              // then
              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(clientIds(response)).containsExactly("root-client");
              assertThat(issuers(response)).containsExactly("https://root.example.com");
            });
  }

  @Test
  void shouldServeTheOwnDocumentOfAPhysicalTenantWithItsOwnAdvertisedRegistration() {
    runnerWith(ROOT_ADVERTISED, TENANT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var response = get(ctx, "", "/physical-tenants/tenanta" + DOCUMENT);

              // then the tenant keeps the property `advertise` through the merge of its
              // configuration, so its own registration is advertised
              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(clientIds(response)).containsExactly("tenanta-client");
              final var client = document(response).path("clients").get(0);
              assertThat(client.path("issuer").asText()).isEqualTo("https://tenanta.example.com");
              assertThat(client.path("id").asText()).isEqualTo("cli");
              assertThat(client.path("authorization_request").path("scope").asText())
                  .isEqualTo("openid offline_access");
            });
  }

  @Test
  void shouldAdvertiseTheRootRegistrationInAPhysicalTenantThatAssignsIt() {
    // given the tenant assigns the root default slot besides its own registration
    final String[] assignRoot = {
      "camunda.physical-tenants.tenanta.security.authentication.providers.assigned[0]=oidc",
      "camunda.physical-tenants.tenanta.security.authentication.providers.assigned[1]=cli",
    };
    runnerWith(ROOT_ADVERTISED, TENANT_ADVERTISED, assignRoot)
        .run(
            ctx -> {
              // when
              final var response = get(ctx, "", "/physical-tenants/tenanta" + DOCUMENT);

              // then both registrations are advertised, as both serve the login of the tenant
              assertThat(clientIds(response))
                  .containsExactlyInAnyOrder("root-client", "tenanta-client");
            });
  }

  @Test
  void shouldAdvertiseARootRegistrationThatOnlyThePhysicalTenantMarksAsAdvertised() {
    // given a named registration of the root that does not advertise, and a tenant overlay that
    // sets nothing but `advertise` on it
    final String[] rootRegistration = {
      "camunda.security.authentication.method=oidc",
      "camunda.security.authentication.providers.oidc.cli.type=public",
      "camunda.security.authentication.providers.oidc.cli.client-id=shared-client",
      "camunda.security.authentication.providers.oidc.cli.issuer-uri=https://shared.example.com",
      "camunda.security.authentication.providers.oidc.cli.authorization-uri=https://shared.example.com/auth",
      "camunda.security.authentication.providers.oidc.cli.token-uri=https://shared.example.com/token",
      "camunda.security.authentication.providers.oidc.cli.jwk-set-uri=https://shared.example.com/jwks",
      "camunda.security.authentication.providers.oidc.cli.redirect-uri={baseUrl}/sso-callback",
    };
    final String[] tenantOverlay = {
      "camunda.physical-tenants.tenanta.security.authentication.providers.assigned[0]=cli",
      "camunda.physical-tenants.tenanta.security.authentication.providers.oidc.cli.advertise=true",
    };

    runnerWith(rootRegistration, tenantOverlay)
        .run(
            ctx -> {
              // when
              final var root = get(ctx, "", DOCUMENT);
              final var tenant = get(ctx, "", "/physical-tenants/tenanta" + DOCUMENT);

              // then the overlay merges per field, so `advertise` reaches the tenant while the
              // inherited client id and issuer stay
              assertThat(document(root).path("clients")).isEmpty();
              assertThat(clientIds(tenant)).containsExactly("shared-client");
              assertThat(issuers(tenant)).containsExactly("https://shared.example.com");
            });
  }

  @Test
  void shouldKeepTheRootDocumentApartFromTheDocumentOfAPhysicalTenant() {
    runnerWith(ROOT_ADVERTISED, TENANT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var root = get(ctx, "", DOCUMENT);
              final var tenant = get(ctx, "", "/physical-tenants/tenanta" + DOCUMENT);

              // then
              assertThat(clientIds(root)).containsExactly("root-client");
              assertThat(clientIds(tenant)).containsExactly("tenanta-client");
            });
  }

  @Test
  void shouldAnswerNotFoundForAnUnknownPhysicalTenant() {
    runnerWith(ROOT_ADVERTISED, TENANT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var response = get(ctx, "", "/physical-tenants/unknown" + DOCUMENT);

              // then
              assertThat(response.getStatus()).isEqualTo(404);
              assertThat(response.getContentAsString()).doesNotContain("client_id");
            });
  }

  @Test
  void shouldServeTheDocumentsBelowTheServletContextPath() {
    runnerWith(ROOT_ADVERTISED, TENANT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var root = get(ctx, CONTEXT_PATH, DOCUMENT);
              final var tenant = get(ctx, CONTEXT_PATH, "/physical-tenants/tenanta" + DOCUMENT);
              final var unknown = get(ctx, CONTEXT_PATH, "/physical-tenants/unknown" + DOCUMENT);

              // then
              assertThat(root.getStatus()).isEqualTo(200);
              assertThat(clientIds(root)).containsExactly("root-client");
              assertThat(tenant.getStatus()).isEqualTo(200);
              assertThat(clientIds(tenant)).containsExactly("tenanta-client");
              assertThat(unknown.getStatus()).isEqualTo(404);
            });
  }

  @Test
  void shouldServeTheDefaultPhysicalTenantAtTheRootAndAtItsPrefix() {
    runnerWith(ROOT_ADVERTISED, TENANT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var root = get(ctx, "", DOCUMENT);
              final var prefixed = get(ctx, "", "/physical-tenants/default" + DOCUMENT);

              // then both address the default tenant, so they give the same document
              assertThat(prefixed.getStatus()).isEqualTo(200);
              assertThat(clientIds(prefixed)).containsExactly("root-client");
              assertThat(document(prefixed)).isEqualTo(document(root));
            });
  }

  @Test
  void shouldServeTheDefaultPhysicalTenantAtItsPrefixWhenNoPhysicalTenantIsConfigured() {
    runnerWith(ROOT_ADVERTISED)
        .run(
            ctx -> {
              // when
              final var prefixed = get(ctx, "", "/physical-tenants/default" + DOCUMENT);

              // then
              assertThat(prefixed.getStatus()).isEqualTo(200);
              assertThat(clientIds(prefixed)).containsExactly("root-client");
            });
  }

  @Test
  void shouldServeAnEmptyClientListWhenNoRegistrationIsAdvertised() {
    runnerWith(withoutAdvertise(ROOT_ADVERTISED))
        .run(
            ctx -> {
              // when
              final var response = get(ctx, "", DOCUMENT);

              // then the endpoint is additive: nothing is advertised until `advertise: true`
              assertThat(response.getStatus()).isEqualTo(200);
              assertThat(document(response).path("clients")).isEmpty();
            });
  }

  // =========================================================================
  // Helpers
  // =========================================================================

  private static String[] withoutAdvertise(final String[] properties) {
    return Arrays.stream(properties)
        .filter(property -> !property.contains(".advertise="))
        .toArray(String[]::new);
  }

  private static WebApplicationContextRunner runnerWith(final String[]... propertySets) {
    var runner =
        new WebApplicationContextRunner()
            .withUserConfiguration(ObjectMapperConfig.class, OcPathsConfig.class)
            .withConfiguration(
                AutoConfigurations.of(
                    CamundaSecurityConfiguration.class,
                    BaseSecurityConfiguration.class,
                    ScopedSecurityChainConfiguration.class,
                    AuthFailureHandlerConfiguration.class,
                    PhysicalTenantSecurityConfiguration.class));
    for (final String[] properties : propertySets) {
      runner = runner.withPropertyValues(properties);
    }
    return runner;
  }

  /** Sends a GET request through every security chain of the context, in their order. */
  private static MockHttpServletResponse get(
      final AssertableWebApplicationContext ctx, final String contextPath, final String path)
      throws Exception {
    final List<SecurityFilterChain> chains =
        ctx.getBeanProvider(SecurityFilterChain.class).orderedStream().toList();
    final var request = new MockHttpServletRequest("GET", contextPath + path);
    request.setContextPath(contextPath);
    request.setServletPath(path);
    final var response = new MockHttpServletResponse();
    new FilterChainProxy(chains).doFilter(request, response, new MockFilterChain());
    return response;
  }

  private static JsonNode document(final MockHttpServletResponse response) throws Exception {
    // an unanswered request ends in an empty 200, so require a real discovery document
    assertThat(response.getContentType()).startsWith("application/json");
    final var document = MAPPER.readTree(response.getContentAsString());
    assertThat(document.path("clients").isArray())
        .as("members of the document: %s", document)
        .isTrue();
    return document;
  }

  private static List<String> clientIds(final MockHttpServletResponse response) throws Exception {
    return document(response).path("clients").findValuesAsText("client_id");
  }

  private static List<String> issuers(final MockHttpServletResponse response) throws Exception {
    return document(response).path("clients").findValuesAsText("issuer");
  }

  @Configuration
  static class ObjectMapperConfig {

    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }
  }
}
