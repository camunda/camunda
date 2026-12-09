/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.log.BackupLogView.UploadedSegment;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.LogId;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;

/**
 * Probes listed {@code .seg} objects by opening their tail: one {@code getRange} of up to 16 KiB
 * returns the footer together with the metadata block, which {@link BackupSegment#open} only
 * fetches separately if it does not fit. The opened {@link BackupSegment} is kept, so selecting an
 * object and reading it never fetches its tail twice.
 *
 * <p>Probes run on the given executor, so the tails of several objects are fetched in parallel.
 * Awaiting a probe that the executor has not started yet runs it on the awaiting thread, so a busy
 * or bounded executor, even one whose slots are all taken by awaiting callers, never deadlocks a
 * probe and only reduces parallelism.
 */
final class SegmentProber {

  private final RetryingObjectReader reader;
  private final Executor executor;

  SegmentProber(final RetryingObjectReader reader, final Executor executor) {
    this.reader = Objects.requireNonNull(reader, "reader");
    this.executor = Objects.requireNonNull(executor, "executor");
  }

  /** Starts probing {@code listed} on the executor. */
  PendingProbe start(final Listed listed, final LogId logId) {
    final var task = new FutureTask<>(() -> probe(listed, logId));
    try {
      executor.execute(task);
    } catch (final RejectedExecutionException e) {
      // awaiting the probe runs it instead
    }
    return new PendingProbe(listed, task);
  }

  /**
   * Opens {@code listed} with its footer and metadata verified, and checks that its footer matches
   * its key and its metadata names {@code logId}. Throws if the store keeps failing.
   */
  Probe probe(final Listed listed, final LogId logId) {
    final String key = listed.object().key();
    final BackupSegment segment;
    try {
      segment =
          BackupSegment.open(
              listed.object().size(),
              (offset, length) ->
                  reader
                      .getRange(key, offset, Math.toIntExact(length))
                      .orElseThrow(
                          () -> new IOException("Segment was deleted after it was listed")));
    } catch (final IOException e) {
      return new Probe.Invalid(
          listed,
          new BackupLogException(
              "Segment %s is corrupt or unreadable: %s".formatted(key, e.getMessage()), e));
    }
    final BackupSegmentFooter footer = segment.footer();
    if (!footer.historyId().equals(listed.key().historyId())
        || footer.indices().last() != listed.key().lastIndex()) {
      return invalid(
          listed,
          "has a footer for history %s ending at index %d, which does not match its key"
              .formatted(footer.historyId(), footer.indices().last()));
    }
    if (!segment.logId().equals(logId)) {
      return invalid(listed, "belongs to %s instead of %s".formatted(segment.logId(), logId));
    }
    return new Probe.Valid(listed, segment);
  }

  private static Probe invalid(final Listed listed, final String reason) {
    return new Probe.Invalid(
        listed, new BackupLogException("Segment %s %s".formatted(listed.object().key(), reason)));
  }

  /** A listed canonical segment key of one log and history. */
  record Listed(BackupSegmentKey key, StoredObject object) {}

  /** The outcome of probing one listed object. */
  sealed interface Probe {

    Listed listed();

    /** The object opened with its footer matching its key and its metadata naming the log. */
    record Valid(Listed listed, BackupSegment segment) implements Probe {

      BackupSegmentFooter footer() {
        return segment.footer();
      }

      long firstIndex() {
        return segment.footer().indices().first();
      }

      UploadedSegment uploaded() {
        return new UploadedSegment(listed.object().key(), segment.footer());
      }
    }

    /** The object is corrupt, belongs to another log, or was deleted, as {@code error} tells. */
    record Invalid(Listed listed, BackupLogException error) implements Probe {}
  }

  /** A probe started on the executor, awaited at most once. */
  record PendingProbe(Listed listed, FutureTask<Probe> task) {

    /**
     * Returns the probe's outcome, running it here if the executor has not started it yet. Rethrows
     * a store failure; if interrupted, cancels the probe and throws.
     */
    Probe await() {
      task.run();
      try {
        return task.get();
      } catch (final InterruptedException e) {
        task.cancel(true);
        Thread.currentThread().interrupt();
        throw BackupLogException.storeFailure(
            "Interrupted while probing " + listed.object().key(), e);
      } catch (final ExecutionException e) {
        if (e.getCause() instanceof final RuntimeException runtime) {
          throw runtime;
        }
        throw BackupLogException.storeFailure("Failed to probe " + listed.object().key(), e);
      }
    }

    /** Cancels the probe, interrupting it if it runs. */
    void cancel() {
      task.cancel(true);
    }
  }
}
