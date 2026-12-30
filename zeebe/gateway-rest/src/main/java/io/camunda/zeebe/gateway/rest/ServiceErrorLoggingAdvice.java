/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest;

import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Logs {@link ServiceException}s that are answered with a 5xx status, except for errors that are
 * expected in large numbers. Each error code is logged at most once per interval.
 *
 * <p>Most of these exceptions are mapped to a {@link ProblemDetail} on a background thread that
 * does not know the request. This advice runs when the response is written, where the route is
 * available.
 */
@NullMarked
@ControllerAdvice(
    annotations = RestController.class,
    assignableTypes = GlobalControllerExceptionHandler.class)
public class ServiceErrorLoggingAdvice implements ResponseBodyAdvice<Object> {

  // Clients cancel long-polling requests as part of normal operation, and an overloaded cluster can
  // reject thousands of requests per second.
  private static final Set<Status> IGNORED_ERROR_CODES =
      EnumSet.of(Status.CANCELLED, Status.RESOURCE_EXHAUSTED);

  private static final Duration LOG_INTERVAL = Duration.ofSeconds(10);

  // One throttle per error code, so that a flood of timeouts does not hide other failures
  private final Map<String, Logger> loggersByErrorCode =
      Arrays.stream(Status.values())
          .filter(status -> !IGNORED_ERROR_CODES.contains(status))
          .map(Enum::name)
          .collect(
              Collectors.toUnmodifiableMap(
                  Function.identity(),
                  code -> new ThrottledLogger(Loggers.REST_LOGGER, LOG_INTERVAL)));

  @Override
  public boolean supports(
      final MethodParameter returnType,
      final Class<? extends HttpMessageConverter<?>> converterType) {
    return true;
  }

  @Override
  public @Nullable Object beforeBodyWrite(
      final @Nullable Object body,
      final MethodParameter returnType,
      final MediaType selectedContentType,
      final Class<? extends HttpMessageConverter<?>> selectedConverterType,
      final ServerHttpRequest request,
      final ServerHttpResponse response) {
    if (body instanceof final ProblemDetail problem) {
      // GatewayErrorMapper sets the error code of a ServiceException as the title
      logServiceError(HttpStatusCode.valueOf(problem.getStatus()), problem.getTitle(), request);
    }
    return body;
  }

  private void logServiceError(
      final HttpStatusCode status,
      final @Nullable String errorCode,
      final ServerHttpRequest request) {
    if (!status.is5xxServerError()) {
      return;
    }
    if (errorCode == null) {
      // every gateway error path sets a title, so a missing one is a programming error
      Loggers.REST_LOGGER.error(
          "Expected REST response to {} {} with status {} to have an error code, but it had none",
          request.getMethod(),
          routeOf(request),
          status.value());
      return;
    }
    final var logger = loggersByErrorCode.get(errorCode);
    if (logger == null) {
      return;
    }
    // the problem detail can contain user input, so it is left out
    logger.warn(
        "Failed to handle REST request {} {}, responding with status {} (error code: {})",
        request.getMethod(),
        routeOf(request),
        status.value(),
        errorCode);
  }

  private static Object routeOf(final ServerHttpRequest request) {
    final var route = attributeOf(request, HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return route != null ? route : "unknown route";
  }

  private static @Nullable Object attributeOf(final ServerHttpRequest request, final String name) {
    return request instanceof final ServletServerHttpRequest servletRequest
        ? servletRequest.getServletRequest().getAttribute(name)
        : null;
  }
}
