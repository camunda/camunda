/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSetParseException;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.io.Closeable;
import java.io.IOException;
import java.net.URL;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs a failure to fetch or parse the JWK Set at WARN, naming the endpoint, which Nimbus does not.
 * A parse failure is reported too, because with additional JWK Set URIs another source can supply
 * the key and nothing else would show this endpoint is broken. Only the redacted endpoint, the
 * exception types and any HTTP status are logged, at most once a minute per kind of failure; the
 * failure is rethrown.
 *
 * @param <C> the security context type
 */
final class JwksFailureLoggingSource<C extends SecurityContext> implements JWKSource<C>, Closeable {

  private static final Logger LOG = LoggerFactory.getLogger(JwksFailureLoggingSource.class);

  private static final String UNREACHABLE =
      "The JWK Set at '{}' could not be retrieved ({}). The next request makes a new attempt.";
  private static final String UNPARSABLE =
      "The JWK Set endpoint '{}' returned an unparsable JWK Set ({}). The next request makes a new"
          + " attempt.";

  private final JWKSource<C> delegate;
  private final String endpoint;

  // One limit per kind of failure, so an endpoint that starts answering garbage warns at once.
  private final WarnRateLimit unreachableWarnings = new WarnRateLimit();
  private final WarnRateLimit unparsableWarnings = new WarnRateLimit();

  JwksFailureLoggingSource(final JWKSource<C> delegate, final URL jwkSetUri) {
    this.delegate = delegate;
    endpoint = UrlRedaction.redact(jwkSetUri);
  }

  @Override
  public List<JWK> get(final JWKSelector jwkSelector, final C context) throws KeySourceException {
    try {
      return delegate.get(jwkSelector, context);
    } catch (final JWKSetUnavailableException failure) {
      final boolean unparsable = failure instanceof JWKSetParseException;
      if ((unparsable ? unparsableWarnings : unreachableWarnings).shouldWarn()) {
        LOG.warn(
            unparsable ? UNPARSABLE : UNREACHABLE, endpoint, FailureDescription.describe(failure));
      }
      throw failure;
    }
  }

  /** Stops the delegate's background refresh, if it has one. */
  @Override
  public void close() throws IOException {
    if (delegate instanceof final Closeable closeable) {
      closeable.close();
    }
  }

  /** The redacted endpoint, so a log line that prints this source says which one it is. */
  @Override
  public String toString() {
    return endpoint;
  }
}
