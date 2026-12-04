/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.Either;
import io.camunda.security.api.model.authz.AuthorizationRejection;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import io.github.netmikey.logunit.api.LogCapturer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.event.Level;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class OptimizeStoreBearerAccessFilterTest {

  private final CamundaAuthenticationProvider authenticationProvider =
      mock(CamundaAuthenticationProvider.class);
  private final AuthorizationCheckPort checkPort = mock(AuthorizationCheckPort.class);
  private final OptimizeStoreBearerAccessFilter filter =
      new OptimizeStoreBearerAccessFilter(authenticationProvider, checkPort);
  private final HttpServletRequest request = mock(HttpServletRequest.class);
  private final HttpServletResponse response = mock(HttpServletResponse.class);
  private final FilterChain chain = mock(FilterChain.class);

  @RegisterExtension
  private final LogCapturer logs =
      LogCapturer.create().captureForType(OptimizeStoreBearerAccessFilter.class, Level.WARN);

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void shouldPassThroughWhenTheRequestCarriesNoBearerToken() throws Exception {
    // when
    filter.doFilter(request, response, chain);

    // then the session path decides instead
    verify(chain).doFilter(request, response);
    verifyNoInteractions(authenticationProvider, checkPort);
  }

  @Test
  void shouldPassThroughAClientWithAGrantWithoutLogging() throws Exception {
    // given
    final var client = CamundaAuthentication.of(b -> b.clientId("reporting"));
    authenticateWithBearerToken(client);
    when(checkPort.check(client, OptimizeStoreBearerAccessFilter.OPTIMIZE_ACCESS))
        .thenReturn(Either.right(null));

    // when
    filter.doFilter(request, response, chain);

    // then
    verify(chain).doFilter(request, response);
    assertThat(logs.getEvents()).isEmpty();
  }

  @Test
  void shouldAllowAClientWithoutAGrantAndLogItOncePerClient() throws Exception {
    // given
    final var client = CamundaAuthentication.of(b -> b.clientId("reporting"));
    authenticateWithBearerToken(client);
    when(checkPort.check(client, OptimizeStoreBearerAccessFilter.OPTIMIZE_ACCESS))
        .thenReturn(
            Either.left(
                new AuthorizationRejection.Permission(
                    AuthorizationResourceType.COMPONENT, PermissionType.ACCESS, "optimize")));

    // when
    filter.doFilter(request, response, chain);
    filter.doFilter(request, response, chain);

    // then
    verify(chain, times(2)).doFilter(request, response);
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getMessage()).contains("Client 'reporting' has no ACCESS");
            });
  }

  @Test
  void shouldLogEachClientWithoutAGrantOnce() throws Exception {
    // given
    when(checkPort.check(any(CamundaAuthentication.class), any()))
        .thenReturn(
            Either.left(
                new AuthorizationRejection.Permission(
                    AuthorizationResourceType.COMPONENT, PermissionType.ACCESS, "optimize")));

    // when
    authenticateWithBearerToken(CamundaAuthentication.of(b -> b.clientId("first")));
    filter.doFilter(request, response, chain);
    authenticateWithBearerToken(CamundaAuthentication.of(b -> b.clientId("second")));
    filter.doFilter(request, response, chain);

    // then
    assertThat(logs.getEvents()).hasSize(2);
  }

  @Test
  void shouldPassThroughAUserWithAGrant() throws Exception {
    // given
    final var user = CamundaAuthentication.of(b -> b.user("demo"));
    authenticateWithBearerToken(user);
    when(checkPort.check(user, OptimizeStoreBearerAccessFilter.OPTIMIZE_ACCESS))
        .thenReturn(Either.right(null));

    // when
    filter.doFilter(request, response, chain);

    // then
    verify(chain).doFilter(request, response);
  }

  @Test
  void shouldReject401AUserWithoutAGrant() throws Exception {
    // given
    final var user = CamundaAuthentication.of(b -> b.user("demo"));
    authenticateWithBearerToken(user);
    when(checkPort.check(user, OptimizeStoreBearerAccessFilter.OPTIMIZE_ACCESS))
        .thenReturn(
            Either.left(
                new AuthorizationRejection.Permission(
                    AuthorizationResourceType.COMPONENT, PermissionType.ACCESS, "optimize")));

    // when
    filter.doFilter(request, response, chain);

    // then
    verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    verifyNoInteractions(chain);
  }

  @Test
  void shouldReject401WhenThePrincipalCannotBeResolved() throws Exception {
    // given
    authenticateWithBearerToken(null);
    when(authenticationProvider.getCamundaAuthentication())
        .thenThrow(new IllegalArgumentException("Neither username nor clientId claim resolved"));

    // when
    filter.doFilter(request, response, chain);

    // then
    verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    verifyNoInteractions(chain, checkPort);
  }

  private void authenticateWithBearerToken(final CamundaAuthentication authentication) {
    final Jwt jwt =
        Jwt.withTokenValue("raw-token-value").header("alg", "none").claim("sub", "x").build();
    SecurityContextHolder.setContext(new SecurityContextImpl(new JwtAuthenticationToken(jwt)));
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(authentication);
  }
}
