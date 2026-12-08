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
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.camunda.authentication.handler.JwksChainTestSupport.CLIENT_ID;
import static io.camunda.authentication.handler.JwksChainTestSupport.ENDPOINT_JWKS;
import static io.camunda.authentication.handler.JwksChainTestSupport.callApi;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.nimbusds.jose.jwk.RSAKey;
import io.camunda.authentication.config.JWSKeySelectorFactory;
import io.camunda.authentication.config.WebSecurityConfig;
import io.camunda.authentication.config.controllers.OidcFlowTestContext;
import io.camunda.security.configuration.OidcAuthenticationConfiguration;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureWebMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * A request that waits for another request's JWKS fetch longer than the cache refresh timeout is
 * answered 503, as Nimbus reports {@code Timeout while waiting for cache refresh}. The factory is
 * replaced with one whose refresh timeout is short and whose read timeout is long, so the first
 * request still holds the fetch when the second one gives up.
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
final class BearerTokenJwksContentionTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .configureStaticDsl(true)
          .options(wireMockConfig().dynamicPort())
          .build();

  private static final RSAKey KEY = JwksChainTestSupport.newKey("kid-1");

  @TestBean(name = "jwsKeySelectorFactory", methodName = "contendedFactory")
  JWSKeySelectorFactory jwsKeySelectorFactory;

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

  /** A refresh timeout of 200ms and a read timeout of 30s; the other bounds are irrelevant here. */
  static JWSKeySelectorFactory contendedFactory() {
    return new JWSKeySelectorFactory() {
      @Override
      protected long getCacheRefreshTimeoutMillis() {
        return 200;
      }

      @Override
      protected int getHttpReadTimeoutMillis() {
        return 30_000;
      }
    };
  }

  @Test
  void shouldAnswer503WhenARequestTimesOutWaitingForTheCacheRefreshOfAnother() {
    // given a JWKS endpoint that answers only after a few seconds
    wireMock.stubFor(
        get(urlEqualTo(ENDPOINT_JWKS))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(JwksChainTestSupport.jwks(KEY))
                    .withFixedDelay(3_000)));
    final var token = JwksChainTestSupport.validToken(KEY, wireMock.getPort());

    // and a first request that holds the fetch
    final var first = CompletableFuture.supplyAsync(() -> callApi(mockMvcTester, token));
    await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> wireMock.findAll(getRequestedFor(urlEqualTo(ENDPOINT_JWKS))).size() == 1);

    // when a second request arrives while that fetch is still running
    final var second = callApi(mockMvcTester, token);

    // then it gives up waiting for the refresh, without a fetch of its own
    assertThat(second).hasStatus(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(second).headers().hasValue("Retry-After", "5");
    assertThat(second.getResponse().getErrorMessage())
        .isEqualTo("Identity provider is unavailable");
    assertThat(wireMock.findAll(getRequestedFor(urlEqualTo(ENDPOINT_JWKS)))).hasSize(1);

    // and the first request still gets the keys
    assertThat(first)
        .succeedsWithin(Duration.ofSeconds(10))
        .satisfies(result -> assertThat(result).hasStatus(HttpStatus.OK));
  }
}
