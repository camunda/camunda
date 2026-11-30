/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.interceptor;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Tells an asynchronous request whether its response reached the client. A long poll can outlive
 * its client's connection: the servlet container does not watch the connection of a request that
 * waits for its result, so the poll is answered anyway, and a response that cannot be written is
 * dropped without an error the controller would see. A controller that must know, because what it
 * hands over is lost otherwise, registers the action to run in {@link #onUndelivered}.
 */
@NullMarked
public final class UndeliveredResponseInterceptor implements HandlerInterceptor {

  private static final String ON_UNDELIVERED =
      UndeliveredResponseInterceptor.class.getName() + ".onUndelivered";

  /** Runs {@code action} if the response of this asynchronous request cannot be sent. */
  public static void onUndelivered(final HttpServletRequest request, final Runnable action) {
    request.setAttribute(ON_UNDELIVERED, action);
  }

  @Override
  public void afterCompletion(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final Object handler,
      final @Nullable Exception ex) {
    if (request.getDispatcherType() != DispatcherType.ASYNC
        || !(request.getAttribute(ON_UNDELIVERED) instanceof final Runnable action)) {
      return;
    }
    try {
      // fails if writing the response failed before, or if the connection is gone now
      response.flushBuffer();
    } catch (final IOException e) {
      action.run();
      return;
    }
    if (ex != null) {
      action.run();
    }
  }
}
