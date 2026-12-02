/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.handler;

import io.camunda.authentication.exception.IdentityProviderUnavailableException;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

public class LoggingAuthenticationFailureHandler implements AuthenticationFailureHandler {

  private static final Logger LOG =
      LoggerFactory.getLogger(LoggingAuthenticationFailureHandler.class);

  private static final String IDENTITY_PROVIDER_UNAVAILABLE = "Identity provider is unavailable";

  /** Seconds a client waits before it asks again. */
  private static final String RETRY_AFTER_SECONDS = "5";

  private final AuthenticationFailureHandler delegate;

  public LoggingAuthenticationFailureHandler(final AuthenticationFailureHandler delegate) {
    this.delegate = delegate;
  }

  @Override
  public void onAuthenticationFailure(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final AuthenticationException exception)
      throws IOException, ServletException {
    // Only AuthenticationServiceException will not be handled by default failure handlers,
    // instead it will be rethrown and bubble up to tomcat, causing an ERROR log.
    if (!AuthenticationServiceException.class.isAssignableFrom(exception.getClass())) {
      delegate.onAuthenticationFailure(request, response, exception);
      return;
    }

    // A token that cannot be verified because the identity provider is unreachable is not a server
    // fault, and a client may retry. JwksFailureLoggingSource reports the outage at WARN, once per
    // interval, so a request logs it at DEBUG only. No exception attribute is set, so the error
    // page is built from the fixed message alone.
    if (exception.getCause() instanceof final IdentityProviderUnavailableException unavailable) {
      LOG.debug(
          "{} while authenticating a bearer token: {}",
          IDENTITY_PROVIDER_UNAVAILABLE,
          unavailable.getMessage());
      response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
      response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, IDENTITY_PROVIDER_UNAVAILABLE);
      return;
    }

    LOG.warn("A technical authentication problem occurred", exception);

    // Setting this attributes will cause Tomcat to initiate
    // rendering an error response, ultimately calling our GlobalErrorController.
    request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, exception);
    response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
  }
}
