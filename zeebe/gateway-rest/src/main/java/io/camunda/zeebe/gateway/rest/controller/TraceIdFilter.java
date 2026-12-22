/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;
import org.springframework.http.ProblemDetail;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps the trace id of a request as a request attribute, so that every error response can include
 * it.
 *
 * <p>The logging context alone is not enough: it is already cleared when the container dispatches
 * to {@code /error}.
 */
@NullMarked
public final class TraceIdFilter extends OncePerRequestFilter {

  public static final String TRACE_ID = "traceId";

  private static final String TRACE_ID_ATTRIBUTE = TraceIdFilter.class.getName() + ".traceId";
  private static final String INVALID_TRACE_ID = "0".repeat(32);

  @Override
  protected void doFilterInternal(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final FilterChain filterChain)
      throws ServletException, IOException {
    final var traceId = MDC.get(TRACE_ID);
    if (traceId != null && !traceId.isBlank() && !INVALID_TRACE_ID.equals(traceId)) {
      request.setAttribute(TRACE_ID_ATTRIBUTE, traceId);
    }
    filterChain.doFilter(request, response);
  }

  /** Returns the trace id of the request, or {@code null} if the request has none. */
  public static @Nullable String getTraceId(final ServletRequest request) {
    return (String) request.getAttribute(TRACE_ID_ATTRIBUTE);
  }

  /** Adds the trace id of the request to the problem detail, if the request has one. */
  public static void addTraceId(final ProblemDetail detail, final ServletRequest request) {
    final var traceId = getTraceId(request);
    if (traceId != null) {
      detail.setProperty(TRACE_ID, traceId);
    }
  }
}
