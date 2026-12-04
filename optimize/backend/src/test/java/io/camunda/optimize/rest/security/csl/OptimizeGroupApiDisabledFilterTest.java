/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class OptimizeGroupApiDisabledFilterTest {

  @ParameterizedTest
  @ValueSource(strings = {"/api/admin/groups", "/api/admin/groups/devs/members/USER/alice"})
  void shouldAnswerTheGroupsApiWith403AndTheReasonWithoutCallingTheChain(final String uri)
      throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", uri);
    final var response = new MockHttpServletResponse();
    final FilterChain chain = mock(FilterChain.class);

    // when
    new OptimizeGroupApiDisabledFilter().doFilter(request, response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(response.getErrorMessage()).isEqualTo(OptimizeGroupApiDisabledFilter.MESSAGE);
    verifyNoInteractions(chain);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/api/admin/roles", "/api/admin/authorizations", "/api/admin/groupsfoo"})
  void shouldLetEveryOtherRequestThrough(final String uri) throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", uri);
    final var response = new MockHttpServletResponse();
    final FilterChain chain = mock(FilterChain.class);

    // when
    new OptimizeGroupApiDisabledFilter().doFilter(request, response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(200);
    verify(chain).doFilter(request, response);
  }

  @Test
  void shouldIgnoreTheContextPathWhenMatching() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/optimize/api/admin/groups");
    request.setContextPath("/optimize");
    final var response = new MockHttpServletResponse();

    // when
    new OptimizeGroupApiDisabledFilter().doFilter(request, response, mock(FilterChain.class));

    // then
    assertThat(response.getStatus()).isEqualTo(403);
  }
}
