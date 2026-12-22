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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Retries a call to Elasticsearch that failed for a reason that may pass: the connection broke, the
 * cluster is overloaded (429) or unavailable (502, 503, 504). Other statuses are not retried. A 503
 * that is permanent, such as one from a red index, is retried until its attempts run out and then
 * reported by the caller. Failures that cannot pass, such as an untrusted certificate or an unknown
 * host, are not retried either. Only reads and idempotent calls may go through {@link #call}: a
 * write that timed out may have been applied. A call that must not run twice goes through {@link
 * #callNonIdempotent}, which retries only an answer that proves the request was not applied.
 */
@NullMarked
public final class Retrier {

  private static final Logger LOG = LoggerFactory.getLogger(Retrier.class);

  private static final Set<Integer> TRANSIENT_STATUSES = Set.of(429, 502, 503, 504);

  private static final Set<Integer> REJECTED_STATUSES = Set.of(429, 503);

  private final RetryDecorator decorator;
  private final RetryDecorator rejectionDecorator;

  public Retrier() {
    this(new Defaults());
  }

  public Retrier(final RetryConfiguration configuration) {
    decorator = new RetryDecorator(configuration, Retrier::isTransient);
    rejectionDecorator = new RetryDecorator(configuration, Retrier::isRejected);
  }

  public <T> T call(final String operation, final Callable<T> callable) throws IOException {
    return run(decorator, operation, callable);
  }

  /**
   * Calls Elasticsearch with a request that must not be sent twice, such as starting a reindex. It
   * is retried only when Elasticsearch itself answered 429 or 503, which means it did not apply the
   * request. A broken connection, a timeout or a gateway answer may hide an applied request, so
   * those fail at once.
   */
  public <T> T callNonIdempotent(final String operation, final Callable<T> callable)
      throws IOException {
    return run(rejectionDecorator, operation, callable);
  }

  private static <T> T run(
      final RetryDecorator decorator, final String operation, final Callable<T> callable)
      throws IOException {
    try {
      return decorator.decorate(operation, callable, result -> false);
    } catch (final IOException | RuntimeException e) {
      throw e;
    } catch (final Exception e) {
      throw new IllegalStateException("Unexpected failure of " + operation, e);
    }
  }

  /**
   * Whether Elasticsearch answered with a client error that no retry can change, such as a 403 for
   * a missing privilege. A 429 is not one, it only asks to try again later.
   */
  public static boolean isNonRetryableClientError(final Throwable error) {
    return switch (error) {
      case final ElasticsearchException e -> isClientError(e.status());
      case final TransportException e -> isClientError(e.statusCode());
      case final ResponseException e -> isClientError(e.getResponse().getStatusCode());
      default -> false;
    };
  }

  private static boolean isClientError(final int status) {
    return status >= 400 && status < 500 && status != 429;
  }

  static boolean isRejected(final Throwable error) {
    return switch (error) {
      case final ElasticsearchException e -> REJECTED_STATUSES.contains(e.status());
      case final ResponseException e -> REJECTED_STATUSES.contains(e.getResponse().getStatusCode());
      default -> false;
    };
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
   * Runs an action that already went through this class, and answers with {@code fallback} when
   * Elasticsearch rejected it with a client error that no retry can change, such as a 403 for a
   * missing privilege, instead of letting the error end the Job with a crash that Kubernetes would
   * retry. Any other failure propagates.
   *
   * @param description what the action does, for the log
   */
  public static <T> T fallbackOnClientError(
      final String description, final Attempt<T> attempt, final T fallback) throws IOException {
    try {
      return attempt.run();
    } catch (final IOException | RuntimeException e) {
      if (!isNonRetryableClientError(e)) {
        throw e;
      }
      LOG.error("Elasticsearch rejected the request to {}", description, e);
      return fallback;
    }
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

  /** An action that may fail with an {@link IOException}. */
  @FunctionalInterface
  public interface Attempt<T> {
    T run() throws IOException;
  }
}
