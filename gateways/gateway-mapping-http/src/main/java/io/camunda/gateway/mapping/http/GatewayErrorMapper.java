/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http;

import io.camunda.gateway.protocol.model.CamundaProblemDetail;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;

public class GatewayErrorMapper {
  public static final Function<String, Exception> RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER =
      msg -> new ServiceException(msg, ServiceException.Status.RESOURCE_EXHAUSTED);
  public static final Function<String, Throwable> REQUEST_CANCELED_EXCEPTION_PROVIDER =
      msg -> new ServiceException(msg, ServiceException.Status.CANCELLED);

  private static final Logger LOG = LoggerFactory.getLogger(GatewayErrorMapper.class);

  /**
   * Maps a {@link ServiceException} to a {@link ProblemDetail}, unwrapping potential Java
   * concurrent exceptions wrapping the causing {@link ServiceException}. The {@link Status} of the
   * service exception is mapped to an HTTP status.
   *
   * @param error the {@link ServiceException}, can be wrapped in a Java concurrent exception
   * @return the problem detail mapping the service exception content respectively
   */
  public static @Nullable ProblemDetail mapErrorToProblem(final @Nullable Throwable error) {
    if (error == null) {
      return null;
    }
    // ServiceExceptions can be wrapped in Java exceptions because they are handled in Java futures
    final var exception = unwrapError(error);
    if (exception instanceof final ServiceException se) {
      return createProblemDetail(
          mapStatus(se.getStatus()),
          Objects.requireNonNullElse(se.getMessage(), ""),
          se.getStatus().name());
    } else if (exception instanceof final AuthenticationException ae) {
      LOG.warn("Expected to handle REST request, but an authentication error occurred", error);
      return createProblemDetail(
          HttpStatus.UNAUTHORIZED,
          Objects.requireNonNullElse(ae.getMessage(), ""),
          HttpStatus.UNAUTHORIZED.name());
    } else if (exception instanceof final AccessDeniedException ade) {
      LOG.warn("Expected to handle REST request, but access was denied", error);
      return createProblemDetail(
          HttpStatus.FORBIDDEN,
          Objects.requireNonNullElse(ade.getMessage(), ""),
          HttpStatus.FORBIDDEN.name());
    } else {
      LOG.error("Expected to handle REST request, but an unexpected error occurred", error);
      return createProblemDetail(
          HttpStatus.INTERNAL_SERVER_ERROR,
          "Unexpected error occurred during the request processing: " + exception.getMessage(),
          exception.getClass().getName());
    }
  }

  /**
   * Unwrapping potential Java concurrent exceptions wrapping the real cause.
   *
   * @param throwable the potentially wrapping Java concurrent exception
   * @return the cause of the exception if wrapped, otherwise the exception itself
   */
  public static Throwable unwrapError(final Throwable throwable) {
    // ServiceExceptions can be wrapped in Java exceptions because they are handled in Java futures
    if (throwable instanceof CompletionException || throwable instanceof ExecutionException) {
      final var cause = throwable.getCause();
      if (cause != null) {
        return cause;
      }
    }
    return throwable;
  }

  /**
   * Creates a {@link ProblemDetail} from a status, detail, and title.
   *
   * @param status the status of the problem
   * @param detail the detail text of the problem
   * @param title the title of the problem
   * @return a problem detail reflecting the provided input
   */
  public static ProblemDetail createProblemDetail(
      final HttpStatusCode status, final String detail, final String title) {
    final var problemDetail = CamundaProblemDetail.forStatusAndDetail(status, detail);
    problemDetail.setTitle(title);
    return problemDetail;
  }

  /**
   * The single source of truth for how a {@link Status} reaches the caller as an HTTP status.
   *
   * <p>Public because a cluster-wide response can carry an error status with a domain body instead
   * of a problem detail — the cluster-wide backup trigger does, to name the physical tenants whose
   * backups are running — and such a response must answer with the same status a problem detail
   * would have.
   */
  public static HttpStatus mapStatus(final Status status) {
    return switch (status) {
      case ABORTED -> HttpStatus.BAD_GATEWAY;
      case UNAVAILABLE, RESOURCE_EXHAUSTED -> HttpStatus.SERVICE_UNAVAILABLE;
      // CANCELLED must not map to SERVICE_UNAVAILABLE. The Java client's HttpRetryStrategy
      // inherits httpclient5's default retriable codes, 429 and 503, so a 503 is re-sent
      // transparently and the caller never learns its request ended; a cancelled long poll would
      // silently become a fresh one. See HttpRetryStrategyTest and
      // PurgeCancelsPendingJobActivationRequestsIT.
      case UNKNOWN, INTERNAL, CANCELLED -> HttpStatus.INTERNAL_SERVER_ERROR;
      case FORBIDDEN -> HttpStatus.FORBIDDEN;
      case NOT_FOUND -> HttpStatus.NOT_FOUND;
      case NOT_ACCEPTABLE -> HttpStatus.NOT_ACCEPTABLE;
      case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
      case ALREADY_EXISTS, INVALID_STATE -> HttpStatus.CONFLICT;
      case INVALID_ARGUMENT -> HttpStatus.BAD_REQUEST;
      case DEADLINE_EXCEEDED -> HttpStatus.GATEWAY_TIMEOUT;
    };
  }
}
