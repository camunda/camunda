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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.Either;
import io.camunda.security.api.model.authz.AuthorizationRejection;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

class OptimizeAdminAccessInterceptorTest {

  private final CamundaAuthenticationProvider authenticationProvider =
      mock(CamundaAuthenticationProvider.class);
  private final AuthorizationCheckPort checkPort = mock(AuthorizationCheckPort.class);
  private final OptimizeAdminAccessInterceptor interceptor =
      new OptimizeAdminAccessInterceptor(authenticationProvider, checkPort);
  private final HttpServletRequest request = mock(HttpServletRequest.class);
  private final HttpServletResponse response = mock(HttpServletResponse.class);
  private final CamundaAuthentication authentication = mock(CamundaAuthentication.class);

  @Test
  void shouldLetAnOptimizeAdminHolderThrough() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(authentication);
    when(checkPort.check(any(CamundaAuthentication.class), any())).thenReturn(Either.right(null));

    // then
    assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
  }

  @Test
  void shouldAskForAccessOnTheOptimizeAdminComponent() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(authentication);
    when(checkPort.check(any(CamundaAuthentication.class), any())).thenReturn(Either.right(null));

    // when
    interceptor.preHandle(request, response, new Object());

    // then
    verify(checkPort)
        .check(
            any(CamundaAuthentication.class),
            argThat(
                required ->
                    required.resourceIds().equals(java.util.List.of("optimize-admin"))
                        && required.resourceType() == AuthorizationResourceType.COMPONENT
                        && required.permissionType() == PermissionType.ACCESS));
  }

  @Test
  void shouldAnswer403WhenThePrincipalHoldsNoOptimizeAdminGrant() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(authentication);
    when(checkPort.check(any(CamundaAuthentication.class), any()))
        .thenReturn(
            Either.left(
                new AuthorizationRejection.Permission(
                    AuthorizationResourceType.COMPONENT, PermissionType.ACCESS, "optimize-admin")));

    // then
    assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
    verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
  }

  @Test
  void shouldAnswer401WhenNobodyIsAuthenticated() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(null);

    // then
    assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
    verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
  }
}
