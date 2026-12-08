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

  /** Name of the shared scheduler thread, so a thread dump identifies it. */
  static final String REFRESH_SCHEDULER_THREAD_NAME = "camunda-jwks-refresh-scheduler";

  /** Name prefix of the virtual threads that run the background fetches. */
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

  /**
   * One daemon thread for all sources: it only hands each fetch to the executor below. Never shut
   * down, hence {@code shutdownOnClose = false}.
   */
  private static final ScheduledExecutorService REFRESH_SCHEDULER =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            final var thread = new Thread(runnable, REFRESH_SCHEDULER_THREAD_NAME);
            thread.setDaemon(true);
            return thread;
          });

  /**
   * Runs the blocking background fetches, one virtual thread per fetch. Virtual threads are always
   * daemon, and unlike Nimbus's default non-daemon pools, nothing keeps the JVM alive.
   */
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
    final var jwkSource = withFailureLogging(createJWKSource(url), url);
    sources.add(jwkSource);
    final var jwsAlgorithms = getJWSAlgorithms();
    return new JWSVerificationKeySelector<>(jwsAlgorithms, jwkSource);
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

    // Every URI is parsed before any source is built, and the sources are registered only once all
    // exist. A selector is created again on each request after a failure, so a source registered
    // before a later URI fails to parse would be registered again, and kept, on every request.
    final var urls =
        Stream.concat(
                Stream.of(jwkSetUri), additionalJwkSetUris.stream().filter(StringUtils::hasText))
            .map(this::toURL)
            .toList();
    final var loggingSources =
        urls.stream().map(url -> withFailureLogging(createJWKSource(url), url)).toList();
    this.sources.addAll(loggingSources);
    final List<JWKSource<SecurityContext>> sources = List.copyOf(loggingSources);

    final var compositeSource = new CompositeJWKSource<>(sources);
    return new JWSVerificationKeySelector<>(getJWSAlgorithms(), compositeSource);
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
      // Neither the value nor the cause: the value may carry credentials, which the parser's
      // message quotes.
      throw new IllegalArgumentException(
          ERROR_INVALID_JWK_SET_URI.formatted(ex.getClass().getSimpleName()));
    }
    // A network URL without a host was not parsed as one, for example "https:/user:s3cret@idp/x"
    // or a password with an unencoded '@'. Its credentials end up in the path, which is logged.
    // Only file: URLs have no host.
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
   * non-daemon per-source pools, which nothing shuts down.
   *
   * <p>The factory wraps the returned source, so its failures are reported at WARN. An override
   * does not need to do this.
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

  /** Reports the source's failures at WARN, also when a subclass overrides createJWKSource. */
  private static JwksFailureLoggingSource<SecurityContext> withFailureLogging(
      final JWKSource<SecurityContext> source, final URL jwkSetUri) {
    return new JwksFailureLoggingSource<>(source, jwkSetUri);
  }

  /**
   * Stops the background refresh of every source this factory built. The refresh scheduler is
   * shared and outlives the factory, and it holds each source it has scheduled, so a source that is
   * never closed keeps polling its endpoint after its Spring context is gone. The shared executors
   * keep running.
   *
   * <p>Nimbus has no closed state: a fetch that is already in flight when this runs schedules one
   * more refresh when it completes, and that source then keeps polling. The window is the length of
   * one fetch (at most the read timeout) at context shutdown, which a closed flag here could not
   * shut, because the background fetch does not pass through this factory's wrapper.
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
   *
   * <p>The JWK Set URI is the only identifier logged, redacted ({@link UrlRedaction}); no token
   * data.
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

    /**
     * Nimbus accepts refresh-ahead time plus refresh timeout equal to the TTL, but then never
     * schedules the refresh, so equality is rejected too.
     */
    Timings {
      if (refreshAhead + refreshTimeout >= timeToLive) {
        throw new IllegalArgumentException(
            ERROR_REFRESH_NOT_SCHEDULED.formatted(refreshAhead, refreshTimeout, timeToLive));
      }
    }
  }
}
