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
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A composite {@link JWKSource} that delegates to multiple underlying JWK sources, returning keys
 * from the first source that produces a non-empty result.
 *
 * <p>Sources are tried in order. A source that throws a {@link KeySourceException} is logged at
 * debug level, with exception types only, and the next source is tried; {@link
 * JwksFailureLoggingSource} reports the outage at warn level.
 *
 * <p>If no source has the key, the result does not depend on the order of the sources:
 *
 * <ul>
 *   <li>If a source could not be reached, its retrieval failure is thrown (503).
 *   <li>If not, the last other failure is thrown.
 *   <li>If every source answered, the result is an empty list (401).
 * </ul>
 *
 * <p>This class is thread-safe: the source list is immutable and each delegate {@link JWKSource} is
 * responsible for its own internal thread safety.
 *
 * @param <C> the security context type
 */
public class CompositeJWKSource<C extends SecurityContext> implements JWKSource<C> {

  private static final Logger LOG = LoggerFactory.getLogger(CompositeJWKSource.class);

  private final List<JWKSource<C>> sources;

  public CompositeJWKSource(final List<JWKSource<C>> sources) {
    this.sources = List.copyOf(sources);
  }

  @Override
  public List<JWK> get(final JWKSelector jwkSelector, final C context) throws KeySourceException {
    KeySourceException unreachable = null;
    KeySourceException otherFailure = null;

    for (int i = 0; i < sources.size(); i++) {
      final JWKSource<C> source = sources.get(i);
      try {
        final List<JWK> keys = source.get(jwkSelector, context);
        if (keys != null && !keys.isEmpty()) {
          return keys;
        }
      } catch (final KeySourceException e) {
        if (LOG.isDebugEnabled()) {
          final var reason = FailureDescription.describe(e);
          if (i < sources.size() - 1) {
            LOG.debug("JWK source [{}] failed ({}), trying next source", source, reason);
          } else {
            LOG.debug("JWK source [{}] failed ({}); no further sources to try", source, reason);
          }
        }
        if (OidcAccessTokenDecoderFactory.isJwksRetrievalFailure(e)) {
          if (unreachable == null) {
            unreachable = e;
          }
        } else {
          otherFailure = e;
        }
      }
    }

    if (unreachable != null) {
      throw unreachable;
    }
    if (otherFailure != null) {
      throw otherFailure;
    }
    return List.of();
  }
}
