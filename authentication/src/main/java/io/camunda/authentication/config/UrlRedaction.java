/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import java.net.URL;

/**
 * Makes a JWK Set URL safe to log, as the Camunda Security Library does: scheme, host, port and
 * path, with the user-info, query and fragment replaced by an ellipsis.
 */
final class UrlRedaction {

  private static final String ELLIPSIS = "…";

  private UrlRedaction() {}

  static String redact(final URL url) {
    final var redacted = new StringBuilder(url.getProtocol()).append("://");
    if (url.getUserInfo() != null) {
      redacted.append(ELLIPSIS).append('@');
    }
    redacted.append(url.getHost());
    if (url.getPort() != -1) {
      redacted.append(':').append(url.getPort());
    }
    redacted.append(url.getPath());
    if (url.getQuery() != null) {
      redacted.append(ELLIPSIS);
    }
    if (url.getRef() != null) {
      redacted.append('#').append(url.getRef().isEmpty() ? "" : ELLIPSIS);
    }
    return redacted.toString();
  }
}
