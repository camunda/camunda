/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import java.util.ArrayList;

/**
 * Describes a failure by its exception types, outermost first, e.g. {@code JWKSetRetrievalException
 * <- SocketTimeoutException}. No messages, because they can contain the URL with credentials.
 */
public final class FailureDescription {

  /** Enough of the chain to name a root cause without turning a log line into a stack trace. */
  private static final int MAX_CAUSE_DEPTH = 4;

  private FailureDescription() {}

  public static String describe(final Throwable failure) {
    final var types = new ArrayList<String>();
    for (var cause = failure;
        cause != null && types.size() < MAX_CAUSE_DEPTH;
        cause = cause.getCause() == cause ? null : cause.getCause()) {
      types.add(cause.getClass().getSimpleName());
    }
    return String.join(" <- ", types);
  }
}
