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
import java.net.URL;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs a failed JWK Set fetch as one WARN per endpoint per minute, naming the redacted endpoint and
 * the exception types, then rethrows it unchanged. A {@link JWKSetParseException} is not logged:
 * the endpoint answered, so it is not an outage.
 *
 * @param <C> the security context type
 */
final class JwksFailureLoggingSource<C extends SecurityContext> implements JWKSource<C> {

  private static final Logger LOG = LoggerFactory.getLogger(JwksFailureLoggingSource.class);

  private final JWKSource<C> delegate;
  private final String endpoint;

  JwksFailureLoggingSource(final JWKSource<C> delegate, final URL jwkSetUri) {
    this.delegate = delegate;
    endpoint = UrlRedaction.redact(jwkSetUri.toString());
  }

  @Override
  public List<JWK> get(final JWKSelector jwkSelector, final C context) throws KeySourceException {
    try {
      return delegate.get(jwkSelector, context);
    } catch (final JWKSetUnavailableException failure) {
      if (!(failure instanceof JWKSetParseException) && WarnRateLimit.shouldWarn(endpoint)) {
        LOG.warn(
            "The JWK Set at '{}' could not be retrieved ({}). The next request makes a new attempt.",
            endpoint,
            FailureDescription.describe(failure));
      }
      throw failure;
    }
  }
}
