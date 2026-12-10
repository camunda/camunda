/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.OutageBackoff;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
 * cause chain, or an error whose type name or message reports, in any case, throttling or
 * unavailability ({@code 503}, {@code 429}, {@code SlowDown}, {@code Unavailable}, ...), such as a
 * GCS {@code StorageException} with code 503 and message {@code Unavailable}. Interruption is never
 * retried, but a socket read timeout is, even though it is an {@link InterruptedIOException}.
 */
final class RetryingObjectReader {

  static final int MAX_ATTEMPTS = 5;
  static final int MAX_PARALLEL_FOOTER_FETCHES = 8;

  /**
   * Room in a metadata block besides its frame index: the directory, the identity with a cluster
   * and tenant ID of up to 65,535 UTF-8 bytes each, and unknown entries.
   */
  static final int METADATA_BYTES_BESIDES_FRAME_INDEX = 1024 * 1024;

  /**
   * Frame index bytes per body byte a valid segment can have at most: each 16-byte index entry
   * describes a zstd frame of more than 8 bytes (4-byte magic number, at least 2-byte frame header,
   * and 3-byte block header), however small the writer's frames are.
   */
  private static final int MAX_FRAME_INDEX_BYTES_PER_BODY_BYTE = 2;

  private static final Duration INITIAL_RETRY_DELAY = Duration.ofMillis(100);
  private static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(5);
  private static final int MAX_CAUSE_DEPTH = 16;

  /** Lower case markers of throttling or unavailability in error type names or messages. */
  private static final List<String> TRANSIENT_MARKERS =
      List.of(
          "429",
          "500",
          "502",
          "503",
          "504",
          "slowdown",
          "throttl",
          "toomanyrequests",
          "too many requests",
          "serverbusy",
          "unavailable",
          "internal error",
          "backend error",
          "bad gateway",
          "gateway timeout");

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

  /**
   * Returns a view of the store whose {@code list} and {@code get} calls retry transient failures,
   * so callers parsing what they read do not retry parsing failures along with them.
   */
  ObjectStore retryingListAndGet() {
    return new ForwardingObjectStore(store) {
      @Override
      public List<StoredObject> list(
          final String prefix, final @Nullable String startAfter, final int limit) {
        return RetryingObjectReader.this.list(prefix, startAfter, limit);
      }

      @Override
      public Optional<byte[]> get(final String key) {
        return RetryingObjectReader.this.get(key);
      }
    };
  }

  boolean exists(final String key) {
    return retrying("look up " + key, () -> store.head(key)).isPresent();
  }

  /**
   * Reads and decodes the 79-byte footer of {@code object}: {@link FooterOutcome.Vanished} if the
   * object no longer exists, or {@link FooterOutcome.Invalid} if it is too short for a footer or
   * its footer is corrupt. Throws if the store keeps failing.
   */
  FooterOutcome footer(final StoredObject object) {
    final String key = object.key();
    if (object.size() < BackupSegmentFooter.LENGTH) {
      return new FooterOutcome.Invalid(
          new BackupLogException(
              "Segment %s of %d bytes is too short for a footer".formatted(key, object.size())));
    }
    final var tail =
        retrying(
            "read the footer of " + key,
            () ->
                store.getRange(
                    key, object.size() - BackupSegmentFooter.LENGTH, BackupSegmentFooter.LENGTH));
    if (tail.isEmpty()) {
      return FooterOutcome.Vanished.INSTANCE;
    }
    try {
      return new FooterOutcome.Found(BackupSegmentFooter.decode(tail.get()));
    } catch (final BackupSegmentException e) {
      return new FooterOutcome.Invalid(
          new BackupLogException("Segment %s has a corrupt footer".formatted(key), e));
    }
  }

  /**
   * Reads the footers of {@code objects} in parallel, at most {@value MAX_PARALLEL_FOOTER_FETCHES}
   * at a time, in the order given. A failure to read one object's footer is kept as its outcome, so
   * it surfaces only if that object is examined.
   */
  List<FooterOutcome> footers(final List<StoredObject> objects) {
    final List<FooterOutcome> footers = new ArrayList<>(objects.size());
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
    return switch (openSegment(object, logId)) {
      case SegmentOutcome.Opened opened -> Optional.of(opened.segment());
      case SegmentOutcome.Vanished ignored -> Optional.empty();
      case SegmentOutcome.Invalid invalid -> throw invalid.error();
    };
  }

  /**
   * Opens {@code object} with its footer and metadata verified: {@link SegmentOutcome.Vanished} if
   * the object no longer exists, or {@link SegmentOutcome.Invalid} if its footer or metadata is
   * corrupt or it belongs to another log than {@code logId}. Throws if the store keeps failing.
   */
  SegmentOutcome openSegment(final StoredObject object, final LogId logId) {
    final String key = object.key();
    final BackupSegment segment;
    try {
      segment =
          BackupSegment.open(
              object.size(),
              (offset, length) -> {
                final int fetchLength = requireMetadataSized(offset, length);
                return retrying("read " + key, () -> store.getRange(key, offset, fetchLength))
                    .orElseThrow(ObjectVanished::new);
              });
    } catch (final ObjectVanished e) {
      return SegmentOutcome.Vanished.INSTANCE;
    } catch (final IOException e) {
      return new SegmentOutcome.Invalid(
          new BackupLogException("Segment %s is corrupt: %s".formatted(key, e.getMessage()), e));
    }
    if (!segment.logId().equals(logId)) {
      return new SegmentOutcome.Invalid(
          new BackupLogException(
              "Segment %s belongs to %s, but was expected to belong to %s"
                  .formatted(key, segment.logId(), logId)));
    }
    return new SegmentOutcome.Opened(segment);
  }

  /**
   * Rejects a range larger than any metadata block before it is fetched into memory. A metadata
   * block is fetched at its offset, which is the body length, while the tail fetched first to find
   * the footer is small enough for any offset.
   */
  private static int requireMetadataSized(final long offset, final long length) throws IOException {
    final long maxLength = Math.min(Integer.MAX_VALUE, maxMetadataBytes(offset));
    if (length > maxLength) {
      throw new IOException(
          "%d bytes of metadata are more than the %d bytes a segment with a body of %d bytes may have"
              .formatted(length, maxLength, offset));
    }
    return (int) length;
  }

  /** The most bytes the metadata block of a segment with a body of {@code bodyLength} may have. */
  static long maxMetadataBytes(final long bodyLength) {
    return METADATA_BYTES_BESIDES_FRAME_INDEX
        + Math.min(bodyLength, Integer.MAX_VALUE) * MAX_FRAME_INDEX_BYTES_PER_BODY_BYTE;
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
    final String type = error.getClass().getSimpleName().toLowerCase(Locale.ROOT);
    final String message =
        Objects.requireNonNullElse(error.getMessage(), "").toLowerCase(Locale.ROOT);
    return TRANSIENT_MARKERS.stream()
        .anyMatch(marker -> type.contains(marker) || message.contains(marker));
  }

  private static FooterOutcome await(
      final CompletableFuture<FooterOutcome> future,
      final List<? extends CompletableFuture<?>> batch) {
    try {
      return future.get();
    } catch (final InterruptedException e) {
      batch.forEach(pending -> pending.cancel(true));
      Thread.currentThread().interrupt();
      throw new BackupLogException("Interrupted while reading segment footers", e);
    } catch (final ExecutionException e) {
      if (e.getCause() instanceof final RuntimeException runtime) {
        return new FooterOutcome.Failed(runtime);
      }
      throw new BackupLogException("Failed to read segment footers", e);
    }
  }

  /** The outcome of reading one object's footer. */
  sealed interface FooterOutcome {

    /**
     * Returns the footer, or empty if the object no longer exists, or throws why it could not be
     * read.
     */
    Optional<BackupSegmentFooter> footer();

    record Found(BackupSegmentFooter value) implements FooterOutcome {
      @Override
      public Optional<BackupSegmentFooter> footer() {
        return Optional.of(value);
      }
    }

    enum Vanished implements FooterOutcome {
      INSTANCE;

      @Override
      public Optional<BackupSegmentFooter> footer() {
        return Optional.empty();
      }
    }

    /** The object is too short for a footer, or its footer is corrupt. */
    record Invalid(BackupLogException error) implements FooterOutcome {
      @Override
      public Optional<BackupSegmentFooter> footer() {
        throw error;
      }
    }

    /** Reading the footer failed, for example because the store kept failing. */
    record Failed(RuntimeException error) implements FooterOutcome {
      @Override
      public Optional<BackupSegmentFooter> footer() {
        throw error;
      }
    }
  }

  /** The outcome of opening one object as a segment. */
  sealed interface SegmentOutcome {

    record Opened(BackupSegment segment) implements SegmentOutcome {}

    enum Vanished implements SegmentOutcome {
      INSTANCE
    }

    /** The object's footer or metadata is corrupt, or it belongs to another log. */
    record Invalid(BackupLogException error) implements SegmentOutcome {}
  }

  /** Pauses between retry attempts; interruptible. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  /** The object was deleted while it was being read. */
  private static final class ObjectVanished extends IOException {}
}
