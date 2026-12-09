/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.it;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.authentication.exception.IdentityProviderUnavailableException;
import io.camunda.authentication.handler.LoggingAuthenticationFailureHandler;
import io.camunda.zeebe.gateway.rest.controller.GlobalErrorController;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;

/**
 * What a client receives from a real embedded Tomcat when a bearer token cannot be verified because
 * the identity provider is unavailable.
 *
 * <p>MockMvc does not perform the servlet container's {@code sendError} → {@code /error} dispatch,
 * so the authentication module's tests cannot show that the {@code Retry-After} header set by
 * {@link LoggingAuthenticationFailureHandler} survives it, or what body the production {@link
 * GlobalErrorController} renders. This boots Tomcat, Spring Security's bearer-token filter with
 * that handler, and the production error controller. The JWT decoder is a stub that throws {@link
 * IdentityProviderUnavailableException}, which is what the production decoder does when the JWK Set
 * cannot be fetched.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = BearerTokenIdpUnavailableIntegrationTest.TestConfig.class)
class BearerTokenIdpUnavailableIntegrationTest {

  private static final String JWKS_URL_IN_THE_CAUSE = "https://user:s3cret@idp.example/jwks?x=1";

  @LocalServerPort private int port;

  @Test
  void shouldAnswer503WithRetryAfterAndTheFixedMessageThroughTomcatsErrorDispatch()
      throws Exception {
    // given a bearer token that cannot be verified because the identity provider is unavailable

    // when
    final HttpResponse<String> response;
    try (var client = HttpClient.newHttpClient()) {
      response =
          client.send(
              HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v2/anything"))
                  .header("Authorization", "Bearer any.token.value")
                  .header("Accept", "application/json")
                  .build(),
              HttpResponse.BodyHandlers.ofString());
    }

    // then
    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(response.headers().firstValue("Retry-After")).contains("5");
    assertThat(response.body())
        .contains("Identity provider is unavailable")
        .doesNotContain("idp.example", "s3cret", "user:");
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration
  @EnableWebSecurity
  @Import(GlobalErrorController.class)
  static class TestConfig {

    @Bean
    JwtDecoder unavailableIdentityProviderDecoder() {
      return token -> {
        throw new IdentityProviderUnavailableException(
            "JWK Set at " + JWKS_URL_IN_THE_CAUSE + " not available",
            new java.io.IOException(JWKS_URL_IN_THE_CAUSE));
      };
    }

    /**
     * As in production, where UNPROTECTED_PATHS contains "/error", the failure forwarding target.
     */
    @Bean
    @Order(0)
    SecurityFilterChain errorPageChain(final HttpSecurity http) throws Exception {
      return http.securityMatcher("/error")
          .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
          .csrf(AbstractHttpConfigurer::disable)
          .build();
    }

    @Bean
    @Order(1)
    SecurityFilterChain bearerTokenChain(final HttpSecurity http, final JwtDecoder decoder)
        throws Exception {
      return http.authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
          .csrf(AbstractHttpConfigurer::disable)
          .oauth2ResourceServer(
              oauth2 ->
                  oauth2
                      .jwt(jwt -> jwt.decoder(decoder))
                      // the wiring of WebSecurityConfig.postProcessBearerTokenFailureHandler
                      .withObjectPostProcessor(
                          new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                            @Override
                            public <O extends BearerTokenAuthenticationFilter> O postProcess(
                                final O filter) {
                              filter.setAuthenticationFailureHandler(
                                  new LoggingAuthenticationFailureHandler(
                                      new AuthenticationEntryPointFailureHandler(
                                          new BearerTokenAuthenticationEntryPoint())));
                              return filter;
                            }
                          }))
          .build();
    }
  }
}
