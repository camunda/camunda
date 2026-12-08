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
 * Reports a failure to fetch or parse the JWK Set from a request, naming the endpoint that failed.
 * Nimbus names no endpoint in its exceptions, and a stack trace per request would flood the log
 * while the provider is down, so the failure is logged here as one WARN line per minute for each
 * kind of failure. A parse failure is reported too, because with additional JWK Set URIs another
 * source can supply the key, and nothing else would show that this endpoint is broken.
 *
 * <p>The failure is rethrown unchanged. {@link OidcAccessTokenDecoderFactory} answers a fetch
 * failure as an unavailable identity provider and a parse failure as a server error. The failure
 * handler logs a parse failure at DEBUG only, so this WARN is its only report. Only the endpoint
 * (redacted, see {@link UrlRedaction}) and the exception types are logged, because an HTTP client's
 * message can embed the URL with its user-info.
 *
 * @param <C> the security context type
 */
final class JwksFailureLoggingSource<C extends SecurityContext> implements JWKSource<C>, Closeable {

  private static final Logger LOG = LoggerFactory.getLogger(JwksFailureLoggingSource.class);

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
      report(failure);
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

  private void report(final JWKSetUnavailableException failure) {
    final boolean unparsable = failure instanceof JWKSetParseException;
    if (!(unparsable ? unparsableWarnings : unreachableWarnings).shouldWarn()) {
      return;
    }
    if (unparsable) {
      LOG.warn(
          "The JWK Set endpoint '{}' returned an unparsable JWK Set ({}). The next request makes a"
              + " new attempt.",
          endpoint,
          FailureDescription.describe(failure));
    } else {
      LOG.warn(
          "The JWK Set at '{}' could not be retrieved ({}). The next request makes a new attempt.",
          endpoint,
          FailureDescription.describe(failure));
    }
  }
}
