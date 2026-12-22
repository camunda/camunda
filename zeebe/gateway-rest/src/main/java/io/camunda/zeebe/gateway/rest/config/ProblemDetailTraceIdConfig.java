/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.config;

import io.camunda.zeebe.gateway.rest.controller.TraceIdFilter;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpRequest;
import org.springframework.http.ProblemDetail;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.ErrorResponse;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Adds the trace id of the request to problem detail responses, to find the matching log lines. */
@NullMarked
@Configuration
public class ProblemDetailTraceIdConfig implements WebMvcConfigurer {

  @Override
  public void addErrorResponseInterceptors(final List<ErrorResponse.Interceptor> interceptors) {
    interceptors.add(new TraceIdInterceptor());
  }

  static final class TraceIdInterceptor implements ErrorResponse.Interceptor {

    @Override
    public void handleError(
        final ProblemDetail detail,
        final @Nullable ErrorResponse errorResponse,
        final HttpRequest request) {
      if (request instanceof final ServletServerHttpRequest servletRequest) {
        TraceIdFilter.addTraceId(detail, servletRequest.getServletRequest());
      }
    }

    @Override
    public void handleError(final ProblemDetail detail, final @Nullable ErrorResponse response) {
      // Spring always calls the request-aware variant above.
    }
  }
}
