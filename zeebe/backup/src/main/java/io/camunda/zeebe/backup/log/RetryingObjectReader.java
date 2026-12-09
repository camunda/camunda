/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.upload.OutageBackoff;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Reads from an {@link ObjectStore} on behalf of {@link BackupLogView}, retrying transient failures
 * with backoff and wrapping the final failure in a {@link BackupLogException}.
 *
 * <p>Transient failures are recognized without provider SDK types: any {@link IOException} in the
 * cause chain, or an error whose type name or message reports, in any case, throttling or
 * unavailability (a standalone {@code 503} or {@code 429}, {@code SlowDown}, {@code Unavailable},
 * ...), such as a GCS {@code StorageException} with code 503 and message {@code Unavailable}.
 * Interruption and corrupt segment data are never retried, but a socket read timeout is.
 */
final class RetryingObjectReader {

  static final int MAX_ATTEMPTS = 5;

  private static final Duration INITIAL_RETRY_DELAY = Duration.ofMillis(100);
  private static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_CAUSE_DEPTH = 16;

  /** HTTP status codes of throttling or unavailability, matched only as standalone numbers. */
  private static final List<String> TRANSIENT_STATUS_CODES =
      List.of("429", "500", "502", "503", "504");

  /** Lower case phrases of throttling or unavailability in error type names or messages. */
  private static final List<String> TRANSIENT_PHRASES =
      List.of(
          "slowdown",
          "throttl",
          "too many requests",
          "toomanyrequests",
          "serverbusy",
          "unavailable",
          "internal error",
          "backend error",
          "bad gateway",
          "gateway timeout");

  private final ObjectStore store;
  private final Sleeper sleeper;

  RetryingObjectReader(final ObjectStore store, final Sleeper sleeper) {
    this.store = Objects.requireNonNull(store, "store");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  List<StoredObject> list(final String prefix, final @Nullable String startAfter, final int limit) {
    return retrying("list " + prefix, () -> store.list(prefix, startAfter, limit));
  }

  Optional<byte[]> get(final String key) {
    return retrying("read " + key, () -> store.get(key));
  }

  Optional<byte[]> getRange(final String key, final long offset, final int length) {
    return retrying("read " + key, () -> store.getRange(key, offset, length));
  }

  /** Opens a stream over a range, retrying to open it; reading the stream is not retried. */
  Optional<InputStream> openRange(final String key, final long offset, final long length) {
    return retrying("open " + key, () -> store.openRange(key, offset, length));
  }

  /** Runs {@code call}, retrying transient failures, and wraps the final failure. */
  <T> T retrying(final String description, final Supplier<T> call) {
    final var backoff = newBackoff();
    for (int attempt = 1; ; attempt++) {
      try {
        return call.get();
      } catch (final BackupLogException e) {
        throw e;
      } catch (final RuntimeException e) {
        if (attempt >= MAX_ATTEMPTS || !isTransient(e)) {
          throw BackupLogException.storeFailure(
              "Failed to %s after %d attempt(s)".formatted(description, attempt), e);
        }
        backOff(backoff, description);
      }
    }
  }

  /** Sleeps for the next backoff delay after a failed attempt. */
  void backOff(final OutageBackoff backoff, final String description) {
    try {
      sleeper.sleep(backoff.onFailure().retryDelay());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BackupLogException.storeFailure("Interrupted while retrying to " + description, e);
    }
  }

  static OutageBackoff newBackoff() {
    return new OutageBackoff(INITIAL_RETRY_DELAY, MAX_RETRY_DELAY);
  }

  /**
   * Whether {@code error} is worth retrying: never after interruption or for corrupt segment data,
   * otherwise when an {@link IOException} or a throttling/unavailability report is in its cause
   * chain.
   */
  static boolean isTransient(final Throwable error) {
    if (Thread.currentThread().isInterrupted()) {
      return false;
    }
    boolean transientCause = false;
    Throwable current = error;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (current instanceof InterruptedException
          || (current instanceof InterruptedIOException
              && !(current instanceof SocketTimeoutException))
          || current instanceof BackupSegmentException
          || current instanceof BackupLogException) {
        return false;
      }
      transientCause |= current instanceof IOException || reportsThrottling(current);
      current = current.getCause();
    }
    return transientCause;
  }

  private static boolean reportsThrottling(final Throwable error) {
    final String type = error.getClass().getSimpleName().toLowerCase(Locale.ROOT);
    final String message =
        Objects.requireNonNullElse(error.getMessage(), "").toLowerCase(Locale.ROOT);
    return containsTransientPhrase(type)
        || containsTransientPhrase(message)
        || containsStatusCode(message);
  }

  private static boolean containsTransientPhrase(final String text) {
    return TRANSIENT_PHRASES.stream().anyMatch(text::contains);
  }

  /** Whether {@code text} has a transient status code that is not part of a longer token. */
  private static boolean containsStatusCode(final String text) {
    for (final String code : TRANSIENT_STATUS_CODES) {
      for (int from = text.indexOf(code); from >= 0; from = text.indexOf(code, from + 1)) {
        final int end = from + code.length();
        if ((from == 0 || !Character.isLetterOrDigit(text.charAt(from - 1)))
            && (end == text.length() || !Character.isLetterOrDigit(text.charAt(end)))) {
          return true;
        }
      }
    }
    return false;
  }

  /** Pauses between retry attempts; interruptible. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }
}
