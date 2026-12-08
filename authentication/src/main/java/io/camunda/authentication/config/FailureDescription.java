/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import java.io.IOException;
import java.util.ArrayList;
import java.util.regex.Pattern;

/**
 * Describes a failure by its exception types, outermost first, e.g. {@code JWKSetRetrievalException
 * <- SocketTimeoutException}. No messages, because they can contain the URL with credentials. The
 * one exception is the status code of an HTTP error, e.g. {@code IOException: HTTP 403}, taken from
 * the message the JDK or Nimbus gives it; the URL and the reason phrase around it are left out. A
 * 404 already reads {@code FileNotFoundException}.
 */
public final class FailureDescription {

  /** Enough of the chain to name a root cause without turning a log line into a stack trace. */
  private static final int MAX_CAUSE_DEPTH = 4;

  /**
   * The start of the message {@code HttpURLConnection} throws for a status of 400 or above, or the
   * one {@code DefaultResourceRetriever} throws for any other non-2xx status.
   */
  private static final Pattern HTTP_STATUS =
      Pattern.compile("^(?:Server returned HTTP response code: (\\d{3}) for URL:|HTTP (\\d{3}):)");

  private FailureDescription() {}

  public static String describe(final Throwable failure) {
    final var types = new ArrayList<String>();
    for (var cause = failure;
        cause != null && types.size() < MAX_CAUSE_DEPTH;
        cause = cause.getCause() == cause ? null : cause.getCause()) {
      types.add(cause.getClass().getSimpleName() + httpStatusOf(cause));
    }
    return String.join(" <- ", types);
  }

  private static String httpStatusOf(final Throwable failure) {
    if (failure.getClass() != IOException.class || failure.getMessage() == null) {
      return "";
    }
    final var status = HTTP_STATUS.matcher(failure.getMessage());
    if (!status.find()) {
      return "";
    }
    return ": HTTP " + (status.group(1) != null ? status.group(1) : status.group(2));
  }
}
