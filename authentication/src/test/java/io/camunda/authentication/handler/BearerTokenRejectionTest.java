/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.handler;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.camunda.authentication.handler.JwksChainTestSupport.CLIENT_ID;
import static io.camunda.authentication.handler.JwksChainTestSupport.ENDPOINT_JWKS;
import static io.camunda.authentication.handler.JwksChainTestSupport.callApi;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.nimbusds.jose.jwk.RSAKey;
import io.camunda.authentication.config.WebSecurityConfig;
import io.camunda.authentication.config.controllers.OidcFlowTestContext;
import io.camunda.security.configuration.OidcAuthenticationConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureWebMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * With the identity provider up, a token the chain cannot accept stays 401: the JWKS outage mapping
 * must not turn a rejected credential into 503. The JWKS endpoint always serves the same key set in
 * this class.
 */
@SuppressWarnings({"SpringBootApplicationProperties", "WrongPropertyKeyValueDelimiter"})
@AutoConfigureMockMvc
@AutoConfigureWebMvc
@SpringBootTest(
    classes = {OidcFlowTestContext.class, WebSecurityConfig.class},
    properties = {
      "camunda.security.authentication.unprotected-api=false",
      "camunda.security.authentication.method=oidc",
      "camunda.security.authentication.oidc.client-id=" + CLIENT_ID,
      "camunda.security.authentication.oidc.redirect-uri=http://localhost/sso-callback",
      "camunda.security.authentication.oidc.clientAuthenticationMethod="
          + OidcAuthenticationConfiguration.CLIENT_AUTHENTICATION_METHOD_PRIVATE_KEY_JWT,
      "camunda.security.authentication.oidc.assertion.keystore.path= ${user.dir}/src/test/resources/keystore.p12",
      "camunda.security.authentication.oidc.assertion.keystore.password=password",
      "camunda.security.authentication.oidc.assertion.keystore.keyAlias=camunda-standalone",
      "camunda.security.authentication.oidc.assertion.keystore.keyPassword=password",
    })
@ActiveProfiles("consolidated-auth")
final class BearerTokenRejectionTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .configureStaticDsl(true)
          .options(wireMockConfig().dynamicPort())
          .build();

  private static final RSAKey KEY = JwksChainTestSupport.newKey("kid-1");
  private static final RSAKey OTHER_KEY = JwksChainTestSupport.newKey("kid-2");

  @Autowired MockMvcTester mockMvcTester;

  @DynamicPropertySource
  static void registerIssuer(final DynamicPropertyRegistry registry) {
    registry.add(
        "camunda.security.authentication.oidc.issuer-uri",
        () -> JwksChainTestSupport.issuer(wireMock.getPort()));
  }

  @BeforeAll
  static void stubDiscovery() {
    JwksChainTestSupport.stubDiscovery(wireMock);
  }

  /** Registered per test, because the extension clears its stubs before each one. */
  @BeforeEach
  void stubJwks() {
    wireMock.stubFor(
        get(urlEqualTo(ENDPOINT_JWKS))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(JwksChainTestSupport.jwks(KEY))));
  }

  @Test
  void shouldAcceptAValidToken() {
    // when
    final var result =
        callApi(mockMvcTester, JwksChainTestSupport.validToken(KEY, wireMock.getPort()));

    // then the setup itself works, so the 401s below are about the token
    assertThat(result).hasStatus(HttpStatus.OK);
  }

  @Test
  void shouldAnswer401ForAnUnknownKid() {
    // when
    final var result =
        callApi(mockMvcTester, JwksChainTestSupport.token(OTHER_KEY, "unknown-kid", issuer()));

    // then
    assertThat(result).hasStatus(HttpStatus.UNAUTHORIZED);
    assertThat(result.getResponse().getHeader("Retry-After")).isNull();
  }

  @Test
  void shouldAnswer401ForAnInvalidSignature() {
    // when the token names a known kid but is signed with another key
    final var result =
        callApi(mockMvcTester, JwksChainTestSupport.token(OTHER_KEY, KEY.getKeyID(), issuer()));

    // then
    assertThat(result).hasStatus(HttpStatus.UNAUTHORIZED);
    assertThat(result.getResponse().getHeader("Retry-After")).isNull();
  }

  private static String issuer() {
    return JwksChainTestSupport.issuer(wireMock.getPort());
  }
}
