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
import static io.camunda.authentication.handler.JwksChainTestSupport.validToken;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.nimbusds.jose.jwk.RSAKey;
import io.camunda.authentication.config.WebSecurityConfig;
import io.camunda.authentication.config.controllers.OidcFlowTestContext;
import io.camunda.security.configuration.OidcAuthenticationConfiguration;
import jakarta.servlet.RequestDispatcher;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureWebMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/**
 * A bearer token that arrives while the JWKS endpoint cannot be reached or answers with an HTTP
 * error is answered 503 with {@code Retry-After}, through the real API security chain. The JWKS
 * endpoint never answers with a usable key set in this class, so no test can warm the cache for
 * another.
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
@ExtendWith(OutputCaptureExtension.class)
final class BearerTokenJwksOutageTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance()
          .configureStaticDsl(true)
          .options(wireMockConfig().dynamicPort())
          .build();

  private static final RSAKey KEY = JwksChainTestSupport.newKey("kid-1");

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

  @Test
  void shouldAnswer503WhenTheJwksEndpointIsSlowerThanTheReadTimeout() {
    // given an endpoint slower than the 3s read timeout
    wireMock.stubFor(
        get(urlEqualTo(ENDPOINT_JWKS))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(JwksChainTestSupport.jwks(KEY))
                    .withFixedDelay(4_500)));

    // when
    final var result = callApi(mockMvcTester, validToken(KEY, wireMock.getPort()));

    // then
    assertIdentityProviderUnavailable(result);
  }

  @Test
  void shouldAnswer503WhenTheJwksEndpointDropsTheConnection() {
    // given
    wireMock.stubFor(
        get(urlEqualTo(ENDPOINT_JWKS))
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    // when
    final var result = callApi(mockMvcTester, validToken(KEY, wireMock.getPort()));

    // then
    assertIdentityProviderUnavailable(result);
  }

  @ParameterizedTest(name = "HTTP {0}")
  @ValueSource(ints = {401, 403, 404, 429, 500, 503})
  void shouldAnswer503WhenTheJwksEndpointAnswersWithAnHttpError(final int status) {
    // given
    wireMock.stubFor(get(urlEqualTo(ENDPOINT_JWKS)).willReturn(aResponse().withStatus(status)));

    // when
    final var result = callApi(mockMvcTester, validToken(KEY, wireMock.getPort()));

    // then
    assertIdentityProviderUnavailable(result);
  }

  @Test
  void shouldKeepAnUnparsableJwkSetAsAServerErrorAndWarnOnce(final CapturedOutput output) {
    // given an endpoint that answers, but not with a JWK Set: a retry reads the same answer
    wireMock.stubFor(
        get(urlEqualTo(ENDPOINT_JWKS))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "text/html")
                    .withBody("<html>login</html>")));

    // when
    final var results =
        IntStream.range(0, 3)
            .mapToObj(i -> callApi(mockMvcTester, validToken(KEY, wireMock.getPort())))
            .toList();

    // then
    assertThat(results)
        .allSatisfy(
            result -> {
              assertThat(result).hasStatus(HttpStatus.INTERNAL_SERVER_ERROR);
              assertThat(result.getResponse().getHeader("Retry-After")).isNull();
            });

    // and the only WARN or ERROR is the JWK Set source's single line, not the failure handler's
    assertThat(output.getOut().lines().filter(line -> line.matches("^\\S+ (WARN|ERROR) .*")))
        .singleElement()
        .asString()
        .contains("WARN", "JwksFailureLoggingSource", "returned an unparsable JWK Set");
  }

  /**
   * The status and message the error page is rendered from, and no exception for it to quote, so
   * the fixed message is all that reaches the caller.
   */
  private static void assertIdentityProviderUnavailable(final MvcTestResult result) {
    assertThat(result).hasStatus(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(result).headers().hasValue("Retry-After", "5");
    assertThat(result.getResponse().getErrorMessage())
        .isEqualTo("Identity provider is unavailable");
    assertThat(result.getRequest().getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isNull();
  }
}
