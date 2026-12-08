/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.nimbusds.jose.jwk.source.JWKSetParseException;
import io.camunda.authentication.exception.IdentityProviderUnavailableException;
import jakarta.servlet.RequestDispatcher;
import java.io.IOException;
import java.net.SocketTimeoutException;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

@ExtendWith(OutputCaptureExtension.class)
final class LoggingAuthenticationFailureHandlerResponseTest {

  private static final String TECHNICAL_PROBLEM = "A technical authentication problem occurred";

  private final AuthenticationFailureHandler delegate = mock(AuthenticationFailureHandler.class);
  private final LoggingAuthenticationFailureHandler handler =
      new LoggingAuthenticationFailureHandler(delegate);
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @Test
  void shouldAnswer503WithRetryAfterWhenTheIdentityProviderIsUnavailable(
      final CapturedOutput output) throws Exception {
    // given the wrapper Spring puts around the exception a decoder throws
    final var unavailable =
        new IdentityProviderUnavailableException(
            "The JWK Set of the identity provider cannot be retrieved",
            new SocketTimeoutException("Read timed out"));
    final var failure = new AuthenticationServiceException(unavailable.getMessage(), unavailable);

    // when
    handler.onAuthenticationFailure(request, response, failure);

    // then
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("5");
    assertThat(response.getErrorMessage()).isEqualTo("Identity provider is unavailable");
    assertThat(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isNull();
    assertThat(output.getAll()).doesNotContain(TECHNICAL_PROBLEM);
    verifyNoInteractions(delegate);
  }

  @Test
  void shouldKeepAnswering500WithoutRetryAfterForAnyOtherTechnicalProblem(
      final CapturedOutput output) throws Exception {
    // given
    final var failure =
        new AuthenticationServiceException("boom", new IllegalStateException("not an outage"));

    // when
    handler.onAuthenticationFailure(request, response, failure);

    // then
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getHeader("Retry-After")).isNull();
    assertThat(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isSameAs(failure);
    assertThat(output.getAll()).contains(TECHNICAL_PROBLEM);
  }

  @Test
  void shouldAnswer500AndLogOnlyAtDebugWhenTheJwkSetCannotBeParsed(final CapturedOutput output)
      throws Exception {
    // given the wrappers Spring puts around the parse failure the JWK Set source throws
    final var parseFailure = new JWKSetParseException("not a JWK Set", new IOException());
    final var decoderFailure = new JwtException("An error occurred", parseFailure);
    final var failure = new AuthenticationServiceException("An error occurred", decoderFailure);
    final var loggerName = LoggingAuthenticationFailureHandler.class.getName();
    Configurator.setLevel(loggerName, Level.DEBUG);

    // when
    try {
      handler.onAuthenticationFailure(request, response, failure);
    } finally {
      Configurator.setLevel(loggerName, (Level) null);
    }

    // then
    assertThat(response.getStatus()).isEqualTo(500);
    assertThat(response.getHeader("Retry-After")).isNull();
    assertThat(request.getAttribute(RequestDispatcher.ERROR_EXCEPTION)).isSameAs(failure);
    assertThat(output.getAll().lines().filter(line -> line.contains("LoggingAuthentication")))
        .singleElement()
        .asString()
        .contains(" DEBUG ", "The JWK Set could not be parsed", "JWKSetParseException");
    assertThat(output.getAll()).doesNotContain(TECHNICAL_PROBLEM).doesNotContain("\tat ");
    verifyNoInteractions(delegate);
  }

  @Test
  void shouldLeaveARejectedCredentialToTheDefaultHandler() throws Exception {
    // given
    final var failure = new BadCredentialsException("bad token");

    // when
    handler.onAuthenticationFailure(request, response, failure);

    // then
    verify(delegate).onAuthenticationFailure(request, response, failure);
    assertThat(response.getHeader("Retry-After")).isNull();
  }
}
