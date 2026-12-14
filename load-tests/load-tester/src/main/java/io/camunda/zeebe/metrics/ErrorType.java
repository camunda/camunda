/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import io.camunda.client.api.command.ClientHttpException;
import io.camunda.client.api.command.ClientStatusException;
import io.grpc.StatusRuntimeException;
import java.util.Locale;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Classifies request failures into a small set of values that are safe to use as metric tags. */
public final class ErrorType {

  /**
   * The end of the engine's rejection for creating an instance by process ID when every version of
   * the definition is suspended: the lookup skips suspended versions, so it finds none.
   */
  private static final String SUSPENDED_DEFINITION_REJECTION = "but no active definition was found";

  private ErrorType() {}

  /** Returns whether the cluster rejected the request because it is under backpressure. */
  public static boolean isBackpressure(final Throwable error) {
    return switch (of(error)) {
      case "grpc_resource_exhausted", "http_429" -> true;
      default -> false;
    };
  }

  /**
   * Returns whether the cluster rejected creating an instance because its process definition is
   * suspended. The engine rejects these on purpose, so the starter is working as intended. The
   * starter has deployed its process before it starts, so it gets this rejection only while the
   * definition is suspended.
   */
  public static boolean isSuspendedDefinition(final Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      final var message = cause.getMessage();
      if (message != null && message.contains(SUSPENDED_DEFINITION_REJECTION)) {
        return true;
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return false;
  }

  /**
   * Returns the gRPC status code, the HTTP status code or the exception class of the failure,
   * looking through {@link CompletionException} and {@link ExecutionException} wrappers.
   */
  public static String of(final Throwable error) {
    Throwable cause = error;
    while ((cause instanceof CompletionException || cause instanceof ExecutionException)
        && cause.getCause() != null) {
      cause = cause.getCause();
    }

    if (cause instanceof final ClientStatusException statusException) {
      return "grpc_" + statusException.getStatusCode().name().toLowerCase(Locale.ROOT);
    } else if (cause instanceof final StatusRuntimeException statusException) {
      return "grpc_" + statusException.getStatus().getCode().name().toLowerCase(Locale.ROOT);
    } else if (cause instanceof final ClientHttpException httpException) {
      return "http_" + httpException.code();
    }
    return cause.getClass().getSimpleName();
  }
}
