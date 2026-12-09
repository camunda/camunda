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
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.OutageBackoff;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Reads from an {@link ObjectStore} on behalf of {@link BackupLogView}, retrying transient failures
 * such as throttling, fetching segment footers with bounded parallelism, and turning integrity
 * failures into {@link BackupLogException}s.
 *
 * <p>Transient failures are recognized without provider SDK types: any {@link IOException} in the
 * cause chain, or an error whose type name or message reports throttling or unavailability ({@code
 * 503}, {@code 429}, {@code SlowDown}, ...). Interruption is never retried.
 */
final class RetryingObjectReader {

  static final int MAX_ATTEMPTS = 5;
  static final int MAX_PARALLEL_FOOTER_FETCHES = 8;
  private static final Duration INITIAL_RETRY_DELAY = Duration.ofMillis(100);
  private static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_CAUSE_DEPTH = 16;
  private static final List<String> TRANSIENT_MARKERS =
      List.of(
          "503",
          "429",
          "SlowDown",
          "Throttl",
          "TooManyRequests",
          "Too Many Requests",
          "ServerBusy");

  private final ObjectStore store;
  private final Executor footerExecutor;
  private final Sleeper sleeper;

  RetryingObjectReader(
      final ObjectStore store, final Executor footerExecutor, final Sleeper sleeper) {
    this.store = Objects.requireNonNull(store, "store");
    this.footerExecutor = Objects.requireNonNull(footerExecutor, "footerExecutor");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  ObjectStore store() {
    return store;
  }

  List<StoredObject> list(final String prefix, final @Nullable String startAfter, final int limit) {
    return retrying("list " + prefix, () -> store.list(prefix, startAfter, limit));
  }

  Optional<byte[]> get(final String key) {
    return retrying("read " + key, () -> store.get(key));
  }

  boolean exists(final String key) {
    return retrying("look up " + key, () -> store.head(key)).isPresent();
  }

  /**
   * Reads and decodes the 79-byte footer of {@code object}, or returns empty if the object no
   * longer exists.
   */
  Optional<BackupSegmentFooter> footer(final StoredObject object) {
    final String key = object.key();
    if (object.size() < BackupSegmentFooter.LENGTH) {
      throw new BackupLogException(
          "Segment %s of %d bytes is too short for a footer".formatted(key, object.size()));
    }
    final var tail =
        retrying(
            "read the footer of " + key,
            () ->
                store.getRange(
                    key, object.size() - BackupSegmentFooter.LENGTH, BackupSegmentFooter.LENGTH));
    if (tail.isEmpty()) {
      return Optional.empty();
    }
    try {
      return Optional.of(BackupSegmentFooter.decode(tail.get()));
    } catch (final BackupSegmentException e) {
      throw new BackupLogException("Segment %s has a corrupt footer".formatted(key), e);
    }
  }

  /**
   * Reads the footers of {@code objects} in parallel, at most {@value MAX_PARALLEL_FOOTER_FETCHES}
   * at a time, in the order given; an object that no longer exists yields an empty footer.
   */
  List<Optional<BackupSegmentFooter>> footers(final List<StoredObject> objects) {
    final List<Optional<BackupSegmentFooter>> footers = new ArrayList<>(objects.size());
    for (int from = 0; from < objects.size(); from += MAX_PARALLEL_FOOTER_FETCHES) {
      final var batch =
          objects.subList(from, Math.min(objects.size(), from + MAX_PARALLEL_FOOTER_FETCHES));
      final var pending =
          batch.stream()
              .map(object -> CompletableFuture.supplyAsync(() -> footer(object), footerExecutor))
              .toList();
      for (final var future : pending) {
        footers.add(await(future, pending));
      }
    }
    return footers;
  }

  /**
   * Opens {@code object} with its footer and metadata verified and checks that it belongs to {@code
   * logId}, or returns empty if the object no longer exists.
   */
  Optional<BackupSegment> open(final StoredObject object, final LogId logId) {
    final String key = object.key();
    final BackupSegment segment;
    try {
      segment =
          BackupSegment.open(
              object.size(),
              (offset, length) ->
                  retrying(
                          "read " + key, () -> store.getRange(key, offset, Math.toIntExact(length)))
                      .orElseThrow(ObjectVanished::new));
    } catch (final ObjectVanished e) {
      return Optional.empty();
    } catch (final IOException e) {
      throw new BackupLogException("Segment %s is corrupt".formatted(key), e);
    }
    if (!segment.logId().equals(logId)) {
      throw new BackupLogException(
          "Segment %s belongs to %s, but was expected to belong to %s"
              .formatted(key, segment.logId(), logId));
    }
    return Optional.of(segment);
  }

  /** Sleeps for the next backoff delay after a failed attempt. */
  void backOff(final OutageBackoff backoff, final String description) {
    try {
      sleeper.sleep(backoff.onFailure().retryDelay());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new BackupLogException("Interrupted while retrying to " + description, e);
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
          || current instanceof InterruptedIOException
          || current instanceof BackupSegmentException
          || current instanceof BackupLogException) {
        return false;
      }
      transientCause |= current instanceof IOException || reportsThrottling(current);
      current = current.getCause();
    }
    return transientCause;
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
          throw new BackupLogException(
              "Failed to %s after %d attempt(s)".formatted(description, attempt), e);
        }
        backOff(backoff, description);
      }
    }
  }

  private static boolean reportsThrottling(final Throwable error) {
    final String type = error.getClass().getSimpleName();
    final String message = Objects.requireNonNullElse(error.getMessage(), "");
    return TRANSIENT_MARKERS.stream()
        .anyMatch(marker -> type.contains(marker) || message.contains(marker));
  }

  private static <T> T await(
      final CompletableFuture<T> future, final List<? extends CompletableFuture<?>> batch) {
    try {
      return future.get();
    } catch (final InterruptedException e) {
      batch.forEach(pending -> pending.cancel(true));
      Thread.currentThread().interrupt();
      throw new BackupLogException("Interrupted while reading segment footers", e);
    } catch (final ExecutionException e) {
      if (e.getCause() instanceof final RuntimeException runtime) {
        throw runtime;
      }
      throw new BackupLogException("Failed to read segment footers", e);
    }
  }

  /** Pauses between retry attempts; interruptible. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  /** The object was deleted while it was being read. */
  private static final class ObjectVanished extends IOException {}
}
