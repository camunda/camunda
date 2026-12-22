/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.gateway.rest.config.ProblemDetailTraceIdConfig.TraceIdInterceptor;
import io.camunda.zeebe.gateway.rest.controller.TraceIdFilter;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

final class ProblemDetailTraceIdConfigTest {

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";

  @AfterEach
  void clearMdc() {
    MDC.remove("traceId");
  }

  @Test
  void shouldAddTraceIdAfterLoggingContextIsCleared() throws Exception {
    // given
    MDC.put("traceId", TRACE_ID);
    final var request = filteredRequest();
    MDC.remove("traceId");

    // when
    final var detail = intercept(request);

    // then
    assertThat(detail.getProperties()).isEqualTo(Map.of("traceId", TRACE_ID));
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "00000000000000000000000000000000"})
  void shouldNotAddTraceIdWithoutValidTrace(final String traceId) throws Exception {
    // given
    MDC.put("traceId", traceId);

    // when
    final var detail = intercept(filteredRequest());

    // then
    assertThat(detail.getProperties()).isNull();
  }

  private static MockHttpServletRequest filteredRequest() throws Exception {
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    new TraceIdFilter().doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
    return request;
  }

  private static ProblemDetail intercept(final MockHttpServletRequest request) {
    final var detail = ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
    new TraceIdInterceptor().handleError(detail, null, new ServletServerHttpRequest(request));
    return detail;
  }
}
