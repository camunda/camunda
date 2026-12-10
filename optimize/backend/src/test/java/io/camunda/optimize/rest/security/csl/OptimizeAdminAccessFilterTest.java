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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.Either;
import io.camunda.security.api.model.authz.AuthorizationRejection;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.port.in.AuthorizationCheckPort;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class OptimizeAdminAccessFilterTest {

  private final CamundaAuthenticationProvider authenticationProvider =
      mock(CamundaAuthenticationProvider.class);
  private final AuthorizationCheckPort checkPort = mock(AuthorizationCheckPort.class);
  private final OptimizeAdminAccessFilter filter =
      new OptimizeAdminAccessFilter(authenticationProvider, checkPort);
  private final MockHttpServletRequest request =
      new MockHttpServletRequest("GET", "/api/admin/roles");
  private final MockHttpServletResponse response = new MockHttpServletResponse();
  private final FilterChain chain = mock(FilterChain.class);
  private final CamundaAuthentication authentication = mock(CamundaAuthentication.class);

  @Test
  void shouldLetAnOptimizeAdminHolderThrough() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(authentication);
    when(checkPort.check(any(CamundaAuthentication.class), any())).thenReturn(Either.right(null));

    // when
    filter.doFilter(request, response, chain);

    // then
    verify(chain).doFilter(request, response);
  }

  @Test
  void shouldAskForAccessOnTheOptimizeAdminComponent() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(authentication);
    when(checkPort.check(any(CamundaAuthentication.class), any())).thenReturn(Either.right(null));

    // when
    filter.doFilter(request, response, chain);

    // then
    verify(checkPort)
        .check(
            any(CamundaAuthentication.class),
            argThat(
                required ->
                    required.resourceIds().equals(List.of("optimize-admin"))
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

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    verifyNoInteractions(chain);
  }

  @Test
  void shouldAnswer401WhenNobodyIsAuthenticated() throws Exception {
    // given
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(null);

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
    verifyNoInteractions(chain);
  }

  @Test
  void shouldCheckARequestWhoseAdminSegmentIsEncoded() throws Exception {
    // given
    final var encoded = new MockHttpServletRequest("GET", "/api/ad%6din/roles");
    when(authenticationProvider.getCamundaAuthentication()).thenReturn(null);

    // when
    filter.doFilter(encoded, response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
  }

  @Test
  void shouldLeaveOtherPathsAlone() throws Exception {
    // given
    final var other = new MockHttpServletRequest("GET", "/api/report");

    // when
    filter.doFilter(other, response, chain);

    // then
    verify(chain).doFilter(other, response);
    verifyNoInteractions(authenticationProvider, checkPort);
  }
}
