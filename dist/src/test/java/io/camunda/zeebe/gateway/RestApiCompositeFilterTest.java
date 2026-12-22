/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.gateway.rest.controller.TraceIdFilter;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

final class RestApiCompositeFilterTest {

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";

  @AfterEach
  void clearMdc() {
    MDC.remove("traceId");
  }

  @Test
  void shouldIncludeTraceIdWhenFilterFails() throws Exception {
    // given
    MDC.put("traceId", TRACE_ID);

    // when
    final var body = new ObjectMapper().readTree(responseOfFailingFilter());

    // then
    assertThat(body.path("traceId").asText()).isEqualTo(TRACE_ID);
    assertThat(body.path("detail").asText()).isEqualTo("broken");
  }

  @Test
  void shouldOmitTraceIdWhenRequestHasNone() throws Exception {
    // when
    final var body = new ObjectMapper().readTree(responseOfFailingFilter());

    // then
    assertThat(body.has("traceId")).isFalse();
    assertThat(body.path("instance").asText()).isEqualTo("/v2/topology");
  }

  private static String responseOfFailingFilter() throws Exception {
    final Filter failingFilter =
        (request, response, chain) -> {
          throw new ServletException("broken");
        };
    final var response = new MockHttpServletResponse();
    new MockFilterChain(
            new HttpServlet() {},
            new TraceIdFilter(),
            new RestApiCompositeFilter(List.of(failingFilter)))
        .doFilter(new MockHttpServletRequest("GET", "/v2/topology"), response);
    return response.getContentAsString();
  }
}
