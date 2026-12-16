/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.transport.TransportException;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import io.camunda.zeebe.util.retry.RetryDecorator;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Callable;
import javax.net.ssl.SSLException;
import org.jspecify.annotations.NullMarked;

/**
 * Retries a call to Elasticsearch that failed for a reason that may pass: the connection broke, the
 * cluster is overloaded (429) or unavailable (502, 503, 504). Other statuses are not retried. A 503
 * that is permanent, such as one from a red index, is retried until its attempts run out and then
 * reported by the caller. Failures that cannot pass, such as an untrusted certificate or an unknown
 * host, are not retried either. Only reads and idempotent calls may go through it: a write that
 * timed out may have been applied.
 */
@NullMarked
public final class Retrier {

  private static final Set<Integer> TRANSIENT_STATUSES = Set.of(429, 502, 503, 504);

  private final RetryDecorator decorator;

  public Retrier() {
    this(new Defaults());
  }

  public Retrier(final RetryConfiguration configuration) {
    decorator = new RetryDecorator(configuration, Retrier::isTransient);
  }

  public <T> T call(final String operation, final Callable<T> callable) throws IOException {
    try {
      return decorator.decorate(operation, callable, result -> false);
    } catch (final IOException | RuntimeException e) {
      throw e;
    } catch (final Exception e) {
      throw new IllegalStateException("Unexpected failure of " + operation, e);
    }
  }

  static boolean isTransient(final Throwable error) {
    return switch (error) {
      case final ElasticsearchException e -> TRANSIENT_STATUSES.contains(e.status());
      // a gateway answer without an ES error body, for example a 503 page from an ingress
      case final TransportException e -> TRANSIENT_STATUSES.contains(e.statusCode());
      // the low-level client throws this for statuses the transport does not turn into an ES error
      case final ResponseException e ->
          TRANSIENT_STATUSES.contains(e.getResponse().getStatusCode());
      // a timeout is an InterruptedIOException too, but nothing interrupted the thread
      case final SocketTimeoutException ignored -> true;
      default ->
          error instanceof IOException
              && !(error instanceof InterruptedIOException)
              && !hasPermanentCause(error);
    };
  }

  /** The low-level client wraps the original failure in a plain IOException, so check causes. */
  private static boolean hasPermanentCause(final Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SSLException || cause instanceof UnknownHostException) {
        return true;
      }
    }
    return false;
  }

  /**
   * Four calls, so three waits: about 5, 15 and 45 seconds, each randomised by up to half and
   * capped at 20. The waits add up to at most 47.5 seconds, so a restarting Elasticsearch gets
   * about that long to come back before the call gives up.
   */
  private static final class Defaults extends RetryConfiguration {

    @Override
    protected int defaultMaxRetries() {
      return 4;
    }

    @Override
    protected Duration defaultMinRetryDelay() {
      return Duration.ofSeconds(5);
    }

    @Override
    protected Duration defaultMaxRetryDelay() {
      return Duration.ofSeconds(20);
    }

    @Override
    protected double defaultRetryDelayMultiplier() {
      return 3.0;
    }
  }
}
