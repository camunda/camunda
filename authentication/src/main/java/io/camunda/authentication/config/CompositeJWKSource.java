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
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A composite {@link JWKSource} that delegates to multiple underlying JWK sources, returning keys
 * from the first source that produces a non-empty result.
 *
 * <p>Sources are tried in order; a failing source is logged at debug level, by exception types
 * only, and the next one is tried. If no source has the key, a retrieval failure is thrown (503)
 * whatever the order, else the last other failure; if every source answered, the result is empty
 * (401).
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
    final List<KeySourceException> failures = new ArrayList<>();
    for (int i = 0; i < sources.size(); i++) {
      final JWKSource<C> source = sources.get(i);
      try {
        final List<JWK> keys = source.get(jwkSelector, context);
        if (keys != null && !keys.isEmpty()) {
          return keys;
        }
      } catch (final KeySourceException e) {
        logFailure(source, e, i == sources.size() - 1);
        failures.add(e);
      }
    }
    if (failures.isEmpty()) {
      return List.of();
    }
    throw failures.stream()
        .filter(OidcAccessTokenDecoderFactory::isJwksRetrievalFailure)
        .findFirst()
        .orElse(failures.getLast());
  }

  private static void logFailure(
      final JWKSource<?> source, final KeySourceException failure, final boolean last) {
    if (LOG.isDebugEnabled()) {
      LOG.debug(
          "JWK source [{}] failed ({}){}",
          source,
          FailureDescription.describe(failure),
          last ? "; no further sources to try" : ", trying next source");
    }
  }
}
