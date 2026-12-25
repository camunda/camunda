/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.authentication.config.WebSecurityConfig;
import io.camunda.authentication.config.controllers.OidcFlowTestContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureWebMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * The CSL discovery endpoint with the security configuration of the Orchestration Cluster as it
 * assembles in the application: {@link WebSecurityConfig} and the cluster's own security chains,
 * not only the chains of CSL. The cluster adds no path for the endpoint, so a chain of the cluster
 * that took the path first would show here.
 *
 * <p>The issuer does not exist. The document comes from the configuration alone, so the endpoint
 * must answer with no identity provider.
 */
@SuppressWarnings({"SpringBootApplicationProperties", "WrongPropertyKeyValueDelimiter"})
@AutoConfigureMockMvc
@AutoConfigureWebMvc
@SpringBootTest(
    classes = {
      OidcFlowTestContext.class,
      WebSecurityConfig.class,
    },
    properties = {
      "camunda.security.authentication.method=oidc",
      "camunda.security.authentication.unprotected-api=false",
      "camunda.security.authentication.oidc.type=public",
      "camunda.security.authentication.oidc.advertise=true",
      "camunda.security.authentication.oidc.client-id=discovery-client",
      "camunda.security.authentication.oidc.issuer-uri=http://issuer.invalid/realms/discovery",
      "camunda.security.authentication.oidc.redirect-uri=http://localhost/sso-callback",
    })
@ActiveProfiles("consolidated-auth")
class OidcDiscoveryEndpointTest {

  private static final String DISCOVERY = "/.well-known/camunda-auth";

  @Autowired MockMvcTester mockMvcTester;

  @Test
  void shouldServeTheAdvertisedClientWithoutCredentialsAndWithoutTheIssuer() {
    // when
    final var result = mockMvcTester.get().uri(DISCOVERY).exchange();

    // then
    assertThat(result)
        .hasStatusOk()
        .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON)
        .bodyJson()
        .extractingPath("$.clients[*].client_id")
        .asList()
        .containsExactly("discovery-client");
  }

  @Test
  void shouldServeTheDocumentToARequestWithAnInvalidBearerToken() {
    // when
    final var result =
        mockMvcTester
            .get()
            .uri(DISCOVERY)
            .header("Authorization", "Bearer not-a-real-token")
            .exchange();

    // then the request needs no credential, and an invalid one does not turn it into a 401
    assertThat(result).hasStatusOk();
  }

  @Test
  void shouldServeTheDocumentOfTheDefaultPhysicalTenantAtItsPrefix() {
    // when
    final var result = mockMvcTester.get().uri("/physical-tenants/default" + DISCOVERY).exchange();

    // then
    assertThat(result)
        .hasStatusOk()
        .bodyJson()
        .extractingPath("$.clients[*].client_id")
        .asList()
        .containsExactly("discovery-client");
  }

  @Test
  void shouldAnswerNotFoundForAnUnknownPhysicalTenant() throws Exception {
    // when
    final var result = mockMvcTester.get().uri("/physical-tenants/unknown" + DISCOVERY).exchange();

    // then
    assertThat(result).hasStatus(HttpStatus.NOT_FOUND);
    assertThat(result.getResponse().getContentAsString()).doesNotContain("client_id");
  }
}
