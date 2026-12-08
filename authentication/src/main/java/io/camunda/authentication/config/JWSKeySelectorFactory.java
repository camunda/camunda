/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.CachingJWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RefreshAheadCachingJWKSetSource.ScheduledRefreshFailed;
import com.nimbusds.jose.jwk.source.RefreshAheadCachingJWKSetSource.UnableToRefreshAheadOfExpirationEvent;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jose.util.events.EventListener;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

/**
 * Factory for creating {@link JWSKeySelector} instances based on a configured set of allowed {@link
 * JWSAlgorithm} values and a JWK Set URI.
 *
 * <p>This class provides a default set of secure algorithms (RSA and EC families).
 */
public class JWSKeySelectorFactory implements AutoCloseable {

  static final String REFRESH_SCHEDULER_THREAD_NAME = "camunda-jwks-refresh-scheduler";

  static final String REFRESH_FETCH_THREAD_NAME_PREFIX = "camunda-jwks-refresh-fetch-";

  private static final Logger LOG = LoggerFactory.getLogger(JWSKeySelectorFactory.class);

  private static final String ERROR_MISSING_JWK_SET_URI = "Missing or empty 'jwkSetUri'";
  private static final String ERROR_INVALID_JWK_SET_URI =
      "Invalid 'jwkSetUri' provided. It could not be converted to a valid URL. Cause: %s";
  private static final String ERROR_REFRESH_NOT_SCHEDULED =
      "The refresh-ahead time (%dms) plus the cache refresh timeout (%dms) must be less than the"
          + " cache time-to-live (%dms), or the background refresh is never scheduled";

  private static final Set<JWSAlgorithm> DEFAULT_JWS_ALGORITHMS =
      Set.of(
          // JWS Algorithm Family: RSA
          JWSAlgorithm.RS256,
          JWSAlgorithm.RS384,
          JWSAlgorithm.RS512,
          // JWS Algorithm Family: EC
          JWSAlgorithm.ES256,
          JWSAlgorithm.ES384,
          JWSAlgorithm.ES512);

  /** Shared by all sources and never shut down; it only hands each fetch to the executor below. */
  private static final ScheduledExecutorService REFRESH_SCHEDULER =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            final var thread = new Thread(runnable, REFRESH_SCHEDULER_THREAD_NAME);
            thread.setDaemon(true);
            return thread;
          });

  /** Runs each blocking background fetch on its own (daemon) virtual thread. */
  static final ExecutorService REFRESH_FETCH_EXECUTOR =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name(REFRESH_FETCH_THREAD_NAME_PREFIX, 0).factory());

  private final Set<JWSAlgorithm> jwsAlgorithms;
  private final Timings timings;

  /** Every source built, so {@link #close()} can stop their scheduled refreshes. */
  private final List<JwksFailureLoggingSource<SecurityContext>> sources =
      new CopyOnWriteArrayList<>();

  public JWSKeySelectorFactory() {
    this(DEFAULT_JWS_ALGORITHMS);
  }

  public JWSKeySelectorFactory(final Set<JWSAlgorithm> jwsAlgorithms) {
    this(jwsAlgorithms, Timings.DEFAULT);
  }

  JWSKeySelectorFactory(final Timings timings) {
    this(DEFAULT_JWS_ALGORITHMS, timings);
  }

  private JWSKeySelectorFactory(final Set<JWSAlgorithm> jwsAlgorithms, final Timings timings) {
    this.jwsAlgorithms = Set.copyOf(jwsAlgorithms);
    this.timings = timings;
  }

  /**
   * Creates a {@link JWSKeySelector} for the given JWK Set URI.
   *
   * @param jwkSetUri the URI of the JWK Set used to verify token signatures
   * @return a {@link JWSVerificationKeySelector} configured with the allowed algorithms
   * @throws IllegalArgumentException if the URI is malformed
   */
  public JWSKeySelector<SecurityContext> createJWSKeySelector(final String jwkSetUri) {
    if (!StringUtils.hasText(jwkSetUri)) {
      throw new IllegalArgumentException(ERROR_MISSING_JWK_SET_URI);
    }

    final var url = toURL(jwkSetUri);
    final var jwkSource = new JwksFailureLoggingSource<>(createJWKSource(url), url);
    sources.add(jwkSource);
    return new JWSVerificationKeySelector<>(getJWSAlgorithms(), jwkSource);
  }

  /**
   * Creates a {@link JWSKeySelector} for the given primary JWK Set URI and optional additional
   * URIs. When additional URIs are provided, a {@link CompositeJWKSource} is used to aggregate keys
   * from all sources.
   *
   * @param jwkSetUri the primary JWK Set URI
   * @param additionalJwkSetUris additional JWK Set URIs to query for key resolution
   * @return a {@link JWSVerificationKeySelector} configured with the allowed algorithms
   * @throws IllegalArgumentException if the primary URI is malformed
   */
  public JWSKeySelector<SecurityContext> createJWSKeySelector(
      final String jwkSetUri, final List<String> additionalJwkSetUris) {
    if (CollectionUtils.isEmpty(additionalJwkSetUris)) {
      return createJWSKeySelector(jwkSetUri);
    }

    if (!StringUtils.hasText(jwkSetUri)) {
      throw new IllegalArgumentException(ERROR_MISSING_JWK_SET_URI);
    }

    // Parse all URIs before registering any source: a selector is created again on each request
    // after a failure, so a partial registration would leak a source per request.
    final var urls =
        Stream.concat(
                Stream.of(jwkSetUri), additionalJwkSetUris.stream().filter(StringUtils::hasText))
            .map(this::toURL)
            .toList();
    final var loggingSources =
        urls.stream()
            .map(url -> new JwksFailureLoggingSource<>(createJWKSource(url), url))
            .toList();
    sources.addAll(loggingSources);
    final List<JWKSource<SecurityContext>> delegates = List.copyOf(loggingSources);
    return new JWSVerificationKeySelector<>(
        getJWSAlgorithms(), new CompositeJWKSource<>(delegates));
  }

  /**
   * Converts a JWK Set URI to a {@link URL}, with validation.
   *
   * @param jwkSetUri the URI as a string
   * @return the corresponding {@link URL}
   * @throws IllegalArgumentException if the URI is not a valid URL
   */
  protected URL toURL(final String jwkSetUri) {
    final URL url;
    try {
      url = URI.create(jwkSetUri).toURL();
    } catch (final MalformedURLException | IllegalArgumentException ex) {
      // Neither the value nor the parser's message, which quotes it: it may carry credentials.
      throw new IllegalArgumentException(
          ERROR_INVALID_JWK_SET_URI.formatted(ex.getClass().getSimpleName()));
    }
    // A network URL without a host, e.g. "https:/user:s3cret@idp/x", has its credentials in the
    // path, which is logged. Only file: URLs have no host.
    if (url.getHost().isEmpty() && !"file".equals(url.getProtocol())) {
      throw new IllegalArgumentException(ERROR_INVALID_JWK_SET_URI.formatted("no host"));
    }
    return url;
  }

  /**
   * Creates a {@link JWKSource} for the given JWK Set URL.
   *
   * <p>Refreshes the cache in the background and bounds each fetch by the HTTP timeouts, so a slow
   * JWKS endpoint does not block concurrent requests. The shared daemon executors replace Nimbus's
   * non-daemon per-source pools, which nothing shuts down. The factory adds the failure logging, so
   * an override need not.
   *
   * @see org.springframework.security.oauth2.jwt.NimbusJwtDecoder.JwkSetUriJwtDecoderBuilder
   * @param jwkSetUri the JWK Set URI
   * @return a {@link JWKSource} for use in verifying JWT signatures
   */
  protected JWKSource<SecurityContext> createJWKSource(final URL jwkSetUri) {
    final var retriever =
        new DefaultResourceRetriever(
            timings.connectTimeout(),
            timings.readTimeout(),
            JWKSourceBuilder.DEFAULT_HTTP_SIZE_LIMIT);
    return JWKSourceBuilder.<SecurityContext>create(jwkSetUri, retriever)
        .cache(timings.timeToLive(), timings.refreshTimeout())
        .refreshAheadCache(
            timings.refreshAhead(),
            refreshFailureListener(jwkSetUri),
            REFRESH_FETCH_EXECUTOR,
            false,
            REFRESH_SCHEDULER,
            false)
        .rateLimited(false)
        .build();
  }

  /**
   * Stops the background refresh of every source this factory built; the shared scheduler outlives
   * the factory and would keep polling them. A fetch already in flight still schedules one more
   * refresh when it completes, because Nimbus has no closed state.
   */
  @Override
  public void close() {
    for (final var source : sources) {
      try {
        source.close();
      } catch (final IOException | RuntimeException e) {
        LOG.debug(
            "Closing the JWK source [{}] failed ({})", source, FailureDescription.describe(e));
      }
    }
    sources.clear();
  }

  /**
   * Logs the background refresh failures Nimbus reports only through its event listener; without it
   * an IdP outage is invisible until the cache expires and decoding starts failing.
   */
  static EventListener<CachingJWKSetSource<SecurityContext>, SecurityContext>
      refreshFailureListener(final URL jwkSetUri) {
    final var redactedUri = UrlRedaction.redact(jwkSetUri);
    // Its own limit, so this WARN does not hide the request-path one when requests start failing.
    final var warnings = new WarnRateLimit();
    return event -> {
      if (event instanceof ScheduledRefreshFailed<SecurityContext> failed
          && warnings.shouldWarn()) {
        LOG.warn(
            "Scheduling the background refresh of the JWK Set at '{}' failed ({}); the cached keys"
                + " will expire unrefreshed unless a later refresh succeeds",
            redactedUri,
            FailureDescription.describe(failed.getException()));
      } else if (event instanceof UnableToRefreshAheadOfExpirationEvent<SecurityContext>
          && warnings.shouldWarn()) {
        LOG.warn(
            "Background refresh of the JWK Set at '{}' failed; keeps serving the cached keys until"
                + " they expire, after which decoding fails if the endpoint is still unavailable",
            redactedUri);
      }
    };
  }

  /**
   * Returns the set of supported JWS algorithms.
   *
   * @return the configured set of allowed {@link JWSAlgorithm} values
   */
  public Set<JWSAlgorithm> getJWSAlgorithms() {
    return jwsAlgorithms;
  }

  /**
   * The timeouts and cache bounds of each JWK Set source, in milliseconds.
   *
   * @param connectTimeout the HTTP connect timeout of a fetch
   * @param readTimeout the HTTP read timeout of a fetch
   * @param timeToLive the maximum staleness of a cached JWK Set
   * @param refreshTimeout how long a caller waits for another thread's in-flight refresh
   * @param refreshAhead the window before expiry in which a request triggers a refresh; the
   *     scheduled refresh runs this plus the refresh timeout before expiry
   */
  record Timings(
      int connectTimeout,
      int readTimeout,
      long timeToLive,
      long refreshTimeout,
      long refreshAhead) {

    /**
     * Nimbus's cache defaults, and 3s HTTP timeouts instead of its 500ms ({@link
     * JWKSourceBuilder#DEFAULT_HTTP_CONNECT_TIMEOUT}), which is tight for a real IdP under ordinary
     * load.
     */
    static final Timings DEFAULT =
        new Timings(
            3_000,
            3_000,
            JWKSourceBuilder.DEFAULT_CACHE_TIME_TO_LIVE,
            JWKSourceBuilder.DEFAULT_CACHE_REFRESH_TIMEOUT,
            JWKSourceBuilder.DEFAULT_REFRESH_AHEAD_TIME);

    // Nimbus accepts refreshAhead + refreshTimeout == timeToLive, but then never schedules the
    // refresh.
    Timings {
      if (refreshAhead + refreshTimeout >= timeToLive) {
        throw new IllegalArgumentException(
            ERROR_REFRESH_NOT_SCHEDULED.formatted(refreshAhead, refreshTimeout, timeToLive));
      }
    }
  }
}
