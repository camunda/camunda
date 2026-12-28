/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static io.camunda.zeebe.backup.upload.JournalHeadMovedException.seekExactly;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.StoreTailLookup.StoreTail;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RaftEntryReader;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Partition-leader log uploader streaming committed Raft journal entries into {@code .seg} v1
 * objects in an {@link ObjectStore} and advancing {@link UploadProgress}.
 *
 * <p>Key invariants:
 *
 * <ul>
 *   <li>Defers silently until {@link HistorySupplier#current()} resolves a cluster identity.
 *   <li>Ensures the history manifest exists before uploading the first segment of a history.
 *   <li>Recovers from the store tail rather than trusting a cursor from a previous leader.
 *   <li>Checks the {@link ObjectStore} tail before declaring an {@link UploadGapException}, so a
 *       new leader that missed {@link UploadProgress} broadcasts resumes without a false gap.
 *   <li>Refuses a store tail the committed journal does not hold, e.g. after an in-place restore
 *       into a store holding a longer log of the same history.
 *   <li>Advances {@link UploadProgress} only once {@link ObjectStore#awaitReplication} confirms the
 *       segment and its history manifest, so compaction never releases the only copy of a log.
 *   <li>Stages and compresses objects with bounded memory (see {@link BackupSegmentUploader}).
 * </ul>
 */
public final class LogUploader {

  public static final int DEFAULT_MAX_OBJECT_BYTES = 16 * 1024 * 1024;
  public static final int DEFAULT_MAX_FRAME_BYTES = BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES;
  public static final int DEFAULT_SPILL_THRESHOLD_BYTES =
      StagingBuffer.DEFAULT_SPILL_THRESHOLD_BYTES;
  public static final String STAGING_FILE_PREFIX = StagingBuffer.TEMP_FILE_PREFIX;
  public static final String STAGING_FILE_SUFFIX = StagingBuffer.TEMP_FILE_SUFFIX;

  /**
   * Segment metadata key marking a segment uploaded after a log-compaction gap. Its value is the
   * first index uploaded after the gap, or a later index bounding it, as 8 big-endian bytes, so
   * store-tail recovery keeps {@code contiguous = false} and can tell whether a newer confirmed
   * backup checkpoint supersedes the gap.
   */
  static final int METADATA_KEY_NON_CONTIGUOUS = 0x7001;

  private static final int LIST_PAGE_SIZE = 1000;
  // Each batch gets its own replication deadline, independent of the retained journal length.
  private static final int REPLICATION_BATCH_SIZE = 128;

  /**
   * How often one {@link #uploadUpTo(long)} call resolves the upload start again after compaction
   * moved the journal head past the next index to upload.
   */
  private static final int MAX_UPLOAD_ATTEMPTS_PER_RUN = 3;

  private static final int MAX_LAG_TIMESTAMP_SCAN_ENTRIES = 64;
  private static final Logger LOG = LoggerFactory.getLogger(LogUploader.class);

  private final int partitionId;
  private final ObjectStore objectStore;
  private final Supplier<JournalReader> readerSupplier;
  private final UploadProgress uploadProgress;
  private final long generation;
  private final Consumer<UploadedPosition> progressListener;
  private final HistorySupplier historySupplier;
  private final Supplier<InitialUploadStart> initialStartSupplier;
  private final LogUploadMetrics metrics;
  private final Tracer tracer;
  private final Options options;
  private final StoreTailLookup storeTailLookup;
  private final BackupSegmentUploader segmentUploader;
  private final RaftEntryReader raftEntryReader = new RaftEntryReader();

  private final ReentrantLock uploadLock = new ReentrantLock();
  private @Nullable UUID manifestVerifiedForHistory;
  private @Nullable UUID manifestReplicatedForHistory;
  private @Nullable KnownContinuity knownContinuity;
  private @Nullable StaleStoreTail staleStoreTail;

  public LogUploader(
      final int partitionId,
      final ObjectStore objectStore,
      final Supplier<JournalReader> readerSupplier,
      final UploadProgress uploadProgress,
      final Consumer<UploadedPosition> progressListener,
      final HistorySupplier historySupplier,
      final Supplier<InitialUploadStart> initialStartSupplier,
      final BackupCompressor compressor,
      final Path scratchDirectory,
      final LogUploadMetrics metrics,
      final Options options,
      final OpenTelemetry openTelemetry) {
    this(
        partitionId,
        objectStore,
        readerSupplier,
        uploadProgress,
        progressListener,
        historySupplier,
        initialStartSupplier,
        compressor,
        scratchDirectory,
        metrics,
        options,
        openTelemetry,
        LIST_PAGE_SIZE);
  }

  LogUploader(
      final int partitionId,
      final ObjectStore objectStore,
      final Supplier<JournalReader> readerSupplier,
      final UploadProgress uploadProgress,
      final Consumer<UploadedPosition> progressListener,
      final HistorySupplier historySupplier,
      final Supplier<InitialUploadStart> initialStartSupplier,
      final BackupCompressor compressor,
      final Path scratchDirectory,
      final LogUploadMetrics metrics,
      final Options options,
      final OpenTelemetry openTelemetry,
      final int listPageSize) {
    if (partitionId < 0) {
      throw new IllegalArgumentException("Expected non-negative partitionId, got " + partitionId);
    }
    this.partitionId = partitionId;
    this.objectStore = Objects.requireNonNull(objectStore, "objectStore");
    this.readerSupplier = Objects.requireNonNull(readerSupplier, "readerSupplier");
    this.uploadProgress = Objects.requireNonNull(uploadProgress, "uploadProgress");
    generation = uploadProgress.generation();
    this.progressListener = Objects.requireNonNull(progressListener, "progressListener");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.initialStartSupplier =
        Objects.requireNonNull(initialStartSupplier, "initialStartSupplier");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    tracer = openTelemetry.getTracer("io.camunda.zeebe.backup");
    this.options = Objects.requireNonNull(options, "options");
    storeTailLookup = new StoreTailLookup(objectStore, listPageSize);
    segmentUploader =
        new BackupSegmentUploader(
            objectStore,
            Objects.requireNonNull(compressor, "compressor"),
            Objects.requireNonNull(scratchDirectory, "scratchDirectory"),
            options);
  }

  /**
   * Uploads committed journal entries up to {@code targetIndex} (inclusive), cutting {@code .seg}
   * objects at {@link Options#maxObjectBytes()} raw bytes and advancing {@link UploadProgress}
   * after each uploaded object.
   *
   * <p>Serialized per partition, so periodic ticks and on-demand backup catch-up never race. A
   * caller waiting for another upload to finish stops waiting when interrupted.
   *
   * @throws UncheckedIOException wrapping an {@link InterruptedIOException} if the calling thread
   *     is interrupted, with its interrupt flag kept set
   */
  public UploadResult uploadUpTo(final long targetIndex) {
    return uploadUpTo(targetIndex, 0L);
  }

  /**
   * Flushes for a backup needing entries from {@code replayStart} (inclusive), or 0 for the normal
   * periodic start. Continuous backups must also cover the bridge from the previous backup.
   */
  public UploadResult uploadUpTo(final long targetIndex, final long replayStart) {
    if (targetIndex < 0L) {
      throw new IllegalArgumentException("Expected non-negative targetIndex, got " + targetIndex);
    }
    try {
      uploadLock.lockInterruptibly();
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      final var interrupted =
          new InterruptedIOException(
              "Interrupted while waiting for the running log upload of partition " + partitionId);
      interrupted.initCause(e);
      throw new UncheckedIOException(interrupted);
    }
    try {
      for (int attempt = 1; ; attempt++) {
        try {
          return attemptUpload(targetIndex, replayStart);
        } catch (final JournalHeadMovedException e) {
          if (attempt >= MAX_UPLOAD_ATTEMPTS_PER_RUN) {
            throw new IllegalStateException(
                "Journal head of partition %d kept moving past the upload in %d attempts"
                    .formatted(partitionId, attempt),
                e);
          }
          LOG.info(
              "Journal head of partition {} moved while uploading ({}); resolving the upload start again",
              partitionId,
              e.getMessage());
        }
      }
    } finally {
      uploadLock.unlock();
    }
  }

  private UploadResult attemptUpload(final long targetIndex, final long replayStart) {
    final var historyOpt = historySupplier.current();
    if (historyOpt.isEmpty()) {
      recordDeferredLag();
      return UploadResult.Deferred.INSTANCE;
    }
    final HistoryInfo history = historyOpt.get();
    final var logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
    final var historyId = history.historyId();
    // Read before the progress and any store I/O, so progress uploaded before a concurrent clear is
    // never recorded after it.
    final long clearWatermark = uploadProgress.clearedAtPosition();
    dropProgressOfOtherHistory(historyId, clearWatermark);

    try (final JournalReader reader = readerSupplier.get()) {
      // Resolving the checkpoint may block on the store. Until then assume no confirmed backup.
      recordUnconfirmedLag(reader, progressOf(historyId));
      final InitialUploadStart initialStart = initialStart(replayStart);
      // Read the head after resolving the checkpoint so its pre-head sentinel stays below it.
      final long journalFirstIndex = reader.seekToFirst();
      final boolean journalHasEntries = reader.hasNext();

      if (!journalHasEntries
          && journalFirstIndex <= 1L
          && uploadProgress.current().isEmpty()
          && initialStart.uploadStartIndex() <= 1L) {
        return new UploadResult.UpToDate(0L, initialStart.confirmedBackupPosition());
      }

      final StartState resolved =
          resolveStartState(
              reader, logId, historyId, journalFirstIndex, initialStart, clearWatermark);
      // Only skip entries after verifying the store tail. The skipped bridge is a gap even
      // when those entries are still in the journal.
      final StartState start =
          options.allowGaps() && replayStart > resolved.resumeAfterIndex() + 1L
              ? new StartState(
                  replayStart - 1L,
                  OptionalLong.empty(),
                  rememberContinuity(historyId, new Continuity.NonContiguous(replayStart)),
                  resolved.requiresProgressReset())
              : resolved;
      final long nextIndexToUpload = start.resumeAfterIndex() + 1L;
      recordLag(
          reader, nextIndexToUpload, start.lastPosition(), initialStart.confirmedCheckpointIndex());
      seekExactly(reader, nextIndexToUpload);
      if (!journalHasEntries
          || nextIndexToUpload > targetIndex
          || !hasEntryAt(reader, nextIndexToUpload)
          || reader.getNextIndex() > targetIndex) {
        return new UploadResult.UpToDate(
            start.resumeAfterIndex(), initialStart.confirmedBackupPosition());
      }

      return uploadBatch(reader, targetIndex, logId, history, start, initialStart, clearWatermark);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to upload backup log for partition " + partitionId, e);
    }
  }

  private UploadResult uploadBatch(
      final JournalReader reader,
      final long targetIndex,
      final LogId logId,
      final HistoryInfo history,
      final StartState start,
      final InitialUploadStart initialStart,
      final long clearWatermark)
      throws IOException {
    final var historyId = history.historyId();
    final var span =
        tracer
            .spanBuilder("camunda.backup.log_upload")
            .setAttribute("camunda.physical_tenant.id", history.tenantId())
            .setAttribute("camunda.partition.id", partitionId)
            .setAttribute("camunda.backup.first_index", start.resumeAfterIndex() + 1L)
            .startSpan();
    try (final var ignored = span.makeCurrent()) {
      ensureHistoryManifest(logId, history);

      long lastUploadedIndex = start.resumeAfterIndex();
      OptionalLong lastPosition = start.lastPosition();
      final Continuity continuity = start.continuity();
      boolean resetProgress = start.requiresProgressReset();
      int objectsWritten = 0;
      long totalCompressedBytes = 0L;
      UploadedPosition latestUploaded = null;

      while (hasEntryAt(reader, lastUploadedIndex + 1L) && reader.getNextIndex() <= targetIndex) {
        final var segment =
            segmentUploader.upload(
                reader,
                lastUploadedIndex + 1L,
                targetIndex,
                logId,
                historyId,
                continuity instanceof final Continuity.NonContiguous nonContiguous
                    ? OptionalLong.of(nonContiguous.sinceIndex())
                    : OptionalLong.empty());
        final BackupSegmentFooter footer = segment.footer();
        awaitReplication(logId, historyId, segment.key());

        lastUploadedIndex = footer.indices().last();
        span.setAttribute("camunda.backup.last_index", lastUploadedIndex);
        if (footer.positions().isPresent()) {
          lastPosition = OptionalLong.of(footer.positions().get().last());
        }
        final var updated =
            new UploadedPosition(
                historyId.toString(), lastUploadedIndex, lastPosition, continuity.contiguous());
        final boolean accepted =
            resetProgress
                ? uploadProgress.resetIfClearedAt(updated, clearWatermark, generation)
                : uploadProgress.advanceIfClearedAt(updated, clearWatermark, generation);
        resetProgress = false;
        // Report what UploadProgress persisted rather than the update itself: advancing over
        // recordless entries keeps the previously uploaded position, and an ignored update keeps
        // the previous progress entirely.
        if (accepted) {
          latestUploaded = persistedProgress(historyId, clearWatermark, updated);
          lastPosition = latestUploaded.position();
          progressListener.accept(latestUploaded);
        } else {
          ensureNotClearedSince(clearWatermark);
          latestUploaded =
              progressOf(historyId)
                  .orElseThrow(
                      () ->
                          new IllegalStateException(
                              "Upload progress of partition %d ignored %s and belongs to another history"
                                  .formatted(partitionId, updated)));
          LOG.warn(
              "Upload progress of partition {} ignored {}, keeping {}",
              partitionId,
              updated,
              latestUploaded);
        }

        objectsWritten++;
        totalCompressedBytes += segment.compressedBytes();
        metrics.recordUploaded(segment.compressedBytes(), footer.latestRecordTimestamp());
        seekExactly(reader, lastUploadedIndex + 1L);
      }

      recordLag(
          reader, lastUploadedIndex + 1L, lastPosition, initialStart.confirmedCheckpointIndex());
      if (latestUploaded == null) {
        return new UploadResult.UpToDate(lastUploadedIndex, initialStart.confirmedBackupPosition());
      }
      return new UploadResult.Uploaded(
          latestUploaded,
          objectsWritten,
          totalCompressedBytes,
          initialStart.confirmedBackupPosition());
    } catch (final JournalHeadMovedException retry) {
      // Compaction can move the journal head mid-batch. uploadUpTo retries from the new head.
      throw retry;
    } catch (final IOException | RuntimeException | Error error) {
      span.setStatus(StatusCode.ERROR);
      span.recordException(error);
      throw error;
    } finally {
      span.end();
    }
  }

  private Optional<UploadedPosition> progressOf(final UUID historyId) {
    return uploadProgress.verified().filter(p -> p.historyId().equals(historyId.toString()));
  }

  /**
   * Drops progress of another history as soon as {@code historyId} is active. That progress does
   * not cover this history's log, so it must not cap compaction until this history uploads.
   */
  private void dropProgressOfOtherHistory(final UUID historyId, final long clearWatermark) {
    final String activeHistoryId = historyId.toString();
    final var otherHistory =
        uploadProgress.current().filter(p -> !p.historyId().equals(activeHistoryId));
    if (otherHistory.isPresent()
        && uploadProgress.clearIfMismatchedHistoryAndClearedAt(
            activeHistoryId, clearWatermark, generation)) {
      LOG.info(
          "Dropped upload progress {} of partition {} on switching to history {}",
          otherHistory.get(),
          partitionId,
          historyId);
    }
  }

  /**
   * Fails this run if a clear raised {@link UploadProgress#clearedAtPosition()} past {@code
   * clearWatermark}: what it uploaded before belongs to the cleared progress.
   */
  private void ensureNotClearedSince(final long clearWatermark) {
    if (generation != uploadProgress.generation()) {
      throw new IllegalStateException(
          "Leadership changed while uploading partition " + partitionId);
    }
    final long clearedAtPosition = uploadProgress.clearedAtPosition();
    if (clearedAtPosition != clearWatermark) {
      throw new IllegalStateException(
          "Upload progress of partition %d was cleared at position %d while uploading"
              .formatted(partitionId, clearedAtPosition));
    }
  }

  /**
   * Returns the progress of {@code historyId} that {@link UploadProgress} holds right after it
   * accepted {@code update}. A clear or history switch right after the update dropped it, so this
   * run must neither broadcast nor resume from {@code update} and fails instead.
   */
  private UploadedPosition persistedProgress(
      final UUID historyId, final long clearWatermark, final UploadedPosition update) {
    final var persisted = progressOf(historyId);
    ensureNotClearedSince(clearWatermark);
    return persisted.orElseThrow(
        () ->
            new IllegalStateException(
                "Upload progress of partition %d no longer holds %s right after recording it"
                    .formatted(partitionId, update)));
  }

  private InitialUploadStart initialStart(final long replayStart) {
    final var initial = Objects.requireNonNull(initialStartSupplier.get(), "initialStart");
    if (replayStart == 0L) {
      return initial;
    }
    final long checkpoint = initial.confirmedCheckpointIndex();
    return new InitialUploadStart(
        checkpoint > 0L ? Math.min(replayStart, checkpoint) : replayStart,
        checkpoint,
        initial.confirmedBackupPosition());
  }

  /** While deferred the history is unknown, so use the last verified progress to estimate lag. */
  private void recordDeferredLag() {
    try (final JournalReader reader = readerSupplier.get()) {
      recordUnconfirmedLag(reader, uploadProgress.verified());
    } catch (final RuntimeException e) {
      LOG.debug("Failed to refresh deferred upload lag metrics on partition {}", partitionId, e);
    }
  }

  private void recordUnconfirmedLag(
      final JournalReader reader, final Optional<UploadedPosition> local) {
    recordLag(
        reader,
        local.map(progress -> progress.index() + 1L).orElseGet(reader::seekToFirst),
        local.map(UploadedPosition::position).orElse(OptionalLong.empty()),
        0L);
  }

  /**
   * Records the journal bytes from {@code nextIndexToUpload} on as lag, and the bytes compaction
   * must retain for uploads as held: those after the entry covering {@code uploadedPosition} or,
   * without one, from the confirmed checkpoint (but not before the journal head).
   */
  private void recordLag(
      final JournalReader reader,
      final long nextIndexToUpload,
      final OptionalLong uploadedPosition,
      final long confirmedCheckpointIndex) {
    reader.seek(nextIndexToUpload);
    final long lagBytes = reader.bytesUntilEnd();
    final OptionalLong oldestPendingTimestamp =
        lagBytes > 0L ? peekOldestPendingRecordTimestamp(reader) : OptionalLong.empty();
    final long heldFromIndex =
        uploadedPosition.isPresent()
            ? firstIndexAfterCoveringEntry(reader, uploadedPosition.getAsLong())
            : Math.max(reader.seekToFirst(), confirmedCheckpointIndex);
    long heldBytes = lagBytes;
    if (heldFromIndex < nextIndexToUpload) {
      reader.seek(heldFromIndex);
      heldBytes = Math.max(lagBytes, reader.bytesUntilEnd());
    }
    PacedJournalReader.settlePacing(reader);
    metrics.recordLag(lagBytes, heldBytes, oldestPendingTimestamp);
  }

  /**
   * Returns the index after the retained entry covering {@code position}. If compaction already
   * removed that entry, {@link JournalReader#seekToAsqn(long)} falls back to the journal head,
   * which then covers nothing and stays held itself.
   */
  private static long firstIndexAfterCoveringEntry(
      final JournalReader reader, final long position) {
    final long seekIndex = reader.seekToAsqn(position);
    if (!reader.hasNext()) {
      return seekIndex;
    }
    final long asqn = reader.next().asqn();
    return asqn >= 0L && asqn <= position ? seekIndex + 1L : seekIndex;
  }

  /** Returns the timestamp of the first record the reader's next entries hold, if any. */
  private OptionalLong peekOldestPendingRecordTimestamp(final JournalReader reader) {
    for (int scanned = 0; scanned < MAX_LAG_TIMESTAMP_SCAN_ENTRIES && reader.hasNext(); scanned++) {
      final RaftEntry entry = raftEntryReader.read(reader.next().data());
      if (entry instanceof RaftEntry.Application) {
        final var rawRecord = entry.records().next();
        if (rawRecord != null && rawRecord.timestamp() > 0L) {
          return OptionalLong.of(rawRecord.timestamp());
        }
      }
    }
    return OptionalLong.empty();
  }

  private StartState resolveStartState(
      final JournalReader reader,
      final LogId logId,
      final UUID historyId,
      final long journalFirstIndex,
      final InitialUploadStart initialStart,
      final long clearWatermark) {
    final long confirmedCheckpointIndex =
        retainedCheckpointIndex(initialStart.confirmedCheckpointIndex(), journalFirstIndex);
    // Where uploads start when this history has no uploads yet; never before the journal head.
    final long freshStartIndex = Math.max(journalFirstIndex, initialStart.uploadStartIndex());
    final var anyLocal = uploadProgress.current();
    final var local = progressOf(historyId);
    if (local.isPresent() && local.get().index() >= journalFirstIndex - 1L) {
      final var matching = local.get();
      if (matching.contiguous()) {
        return new StartState(matching.index(), matching.position(), Continuity.CONTIGUOUS, false);
      }
      // The next uploaded object persists the continuity, e.g. contiguous once a newer confirmed
      // backup checkpoint supersedes the gap.
      final Continuity continuity =
          rememberContinuity(
              historyId,
              knownContinuity(logId, historyId, journalFirstIndex, matching.index())
                  .supersededBy(confirmedCheckpointIndex));
      return new StartState(matching.index(), matching.position(), continuity, false);
    }

    // An inherited cursor may come from a different store, so check the store tail first.
    // Replace it atomically on recovery or first upload, so a failed write cannot lose the hint.
    final boolean resetProgress = anyLocal.isPresent() && local.isEmpty();
    final var sameHistory = anyLocal.filter(p -> p.historyId().equals(historyId.toString()));
    final long diskIndex = resetProgress ? sameHistory.map(UploadedPosition::index).orElse(0L) : 0L;
    final var cached =
        Optional.ofNullable(staleStoreTail).filter(t -> t.historyId().equals(historyId));
    staleStoreTail = null;
    final long verificationStart = System.nanoTime();
    final Optional<StoreTail> storeTail;
    final OptionalLong storeLastIndex;
    if (cached.isPresent()) {
      storeTail = Optional.empty();
      storeLastIndex = cached.get().lastIndex();
    } else {
      storeTail = storeTailLookup.find(logId, historyId, journalFirstIndex - 1L);
      storeLastIndex =
          storeTail.map(tail -> OptionalLong.of(tail.index())).orElse(OptionalLong.empty());
    }
    final boolean storeChanged = diskIndex > storeLastIndex.orElse(0L);
    if (storeChanged && cached.isEmpty()) {
      LOG.warn(
          "Ignoring persisted upload index {} of partition {}: the configured backup store ends at index {}. The store or prefix may have changed.",
          diskIndex,
          partitionId,
          storeLastIndex.isPresent() ? storeLastIndex.getAsLong() : "none");
    }
    if (storeTail.isPresent() && storeTail.get().index() >= journalFirstIndex - 1L) {
      final var tail = storeTail.get();
      final var covered = sameHistory.filter(cursor -> cursor.index() <= tail.index());
      final var range =
          new RecoveryRange(freshStartIndex, covered.filter(UploadedPosition::contiguous));
      if (!range.verify(reader, logId, historyId, journalFirstIndex, tail)) {
        LOG.warn(
            "Incomplete upload range on partition {}; replaying from index {}",
            partitionId,
            freshStartIndex);
        return new StartState(
            freshStartIndex - 1L,
            OptionalLong.empty(),
            rememberContinuity(
                historyId,
                new Continuity.NonContiguous(freshStartIndex)
                    .supersededBy(confirmedCheckpointIndex)),
            true);
      }
      final Continuity markerlessContinuity =
          covered.isPresent() && !covered.get().contiguous()
              ? new Continuity.NonContiguous(covered.get().index())
              : Continuity.CONTIGUOUS;
      final Continuity continuity =
          continuityOf(tail, markerlessContinuity).supersededBy(confirmedCheckpointIndex);
      LOG.info(
          "Verified backup store tail on partition {} in {} ms (local index {}, store index {})",
          partitionId,
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - verificationStart),
          sameHistory.isPresent() ? sameHistory.get().index() : "none",
          tail.index());
      final var recovered =
          new UploadedPosition(
              historyId.toString(), tail.index(), range.provenPosition(), continuity.contiguous());
      return recoverStoreTail(historyId, recovered, continuity, resetProgress, clearWatermark);
    }

    if (storeChanged && (storeLastIndex.isEmpty() || options.allowGaps())) {
      return new StartState(
          journalFirstIndex - 1L,
          OptionalLong.empty(),
          rememberContinuity(
              historyId,
              new Continuity.NonContiguous(journalFirstIndex)
                  .supersededBy(confirmedCheckpointIndex)),
          true);
    }
    if (local.isEmpty() && storeLastIndex.isEmpty()) {
      return freshStart(
          historyId,
          journalFirstIndex,
          initialStart,
          freshStartIndex,
          confirmedCheckpointIndex,
          resetProgress);
    }
    final long expectedNextIndex =
        storeLastIndex.isPresent() ? storeLastIndex.getAsLong() + 1L : local.get().index() + 1L;
    return startAfterGap(
        historyId,
        expectedNextIndex,
        journalFirstIndex,
        freshStartIndex,
        storeLastIndex,
        resetProgress,
        confirmedCheckpointIndex);
  }

  /**
   * Refuses to adopt a store tail the committed journal does not hold: one past the journal's end,
   * or one whose latest record position differs from the journal's up to the tail index. Both
   * typically mean an in-place restore into a store that already holds a longer log of this
   * history; adopting its tail would skip the restored log's own entries and mix the stored ones
   * into the next backups.
   */
  private void ensureJournalHoldsStoreTail(
      final JournalReader reader,
      final UUID historyId,
      final long tailIndex,
      final long journalFirstIndex,
      final RecoveryRange range,
      final long rangeStart) {
    if (tailIndex < journalFirstIndex) {
      // Compacted right up to the tail, so the journal holds nothing to compare.
      return;
    }
    final var position = range.provenPosition();
    seekExactly(reader, tailIndex);
    if (!hasEntryAt(reader, tailIndex)) {
      throw divergentStoreTail(
          historyId,
          tailIndex,
          position,
          "the committed journal ends at index " + reader.seekToLast());
    }
    // Without a proven position, compare just the retained entries known to be recordless.
    final long nextIndex;
    if (position.isPresent()) {
      nextIndex = reader.seekToAsqn(position.getAsLong());
    } else {
      nextIndex = Math.max(journalFirstIndex, rangeStart);
      seekExactly(reader, nextIndex);
    }
    if (!journalMatchesRange(reader, nextIndex, tailIndex, rangeStart, range)) {
      throw divergentStoreTail(
          historyId,
          tailIndex,
          position,
          "the committed journal holds other records up to that index");
    }
  }

  /**
   * A record in the checked segments must match exactly. If they are all recordless, the journal
   * may have advanced past the cursor position before that range, but not inside it. Compaction may
   * already have removed all records up to the tail.
   */
  private boolean journalMatchesRange(
      final JournalReader reader,
      long nextIndex,
      final long index,
      final long rangeStart,
      final RecoveryRange range) {
    if (nextIndex > index) {
      final long firstIndex = reader.seekToFirst();
      if (firstIndex > index) {
        throw new JournalHeadMovedException(index, firstIndex);
      }
      // The journal reaches the proven position only after the store tail.
      return false;
    }
    long latestPosition = -1L;
    while (nextIndex <= index && hasEntryAt(reader, nextIndex)) {
      final var records = raftEntryReader.read(reader.next().data()).records();
      PacedJournalReader.settlePacing(reader);
      for (var record = records.next(); record != null; record = records.next()) {
        if (range.lastRecord.isPresent()
            ? record.position() > range.lastRecord.getAsLong()
            : nextIndex >= rangeStart) {
          return false;
        }
        latestPosition = record.position();
      }
      nextIndex++;
    }
    return latestPosition < 0L || latestPosition >= range.provenPosition().orElse(-1L);
  }

  private IllegalStateException divergentStoreTail(
      final UUID historyId,
      final long tailIndex,
      final OptionalLong position,
      final String journalState) {
    final String message =
        ("Refusing to resume log uploads of partition %d, history %s from the object store tail at"
                + " index %d (position %s), since %s. This typically indicates an in-place restore"
                + " into a store that already holds a longer log of this history")
            .formatted(
                partitionId,
                historyId,
                tailIndex,
                position.isPresent() ? position.getAsLong() : "none",
                journalState);
    LOG.error(message);
    return new IllegalStateException(message);
  }

  private StartState recoverStoreTail(
      final UUID historyId,
      final UploadedPosition recovered,
      final Continuity continuity,
      final boolean resetProgress,
      final long clearWatermark) {
    rememberContinuity(historyId, continuity);
    final boolean recorded =
        resetProgress
            ? uploadProgress.resetIfClearedAt(recovered, clearWatermark, generation)
            : uploadProgress.advanceIfClearedAt(recovered, clearWatermark, generation);
    if (!recorded) {
      ensureNotClearedSince(clearWatermark);
      // Resuming from the store tail would skip what this progress does not cover; let the next
      // run resolve the start again.
      throw new IllegalStateException(
          "Upload progress of partition %d ignored %s recovered from the object store"
              .formatted(partitionId, recovered));
    }
    final var persisted = persistedProgress(historyId, clearWatermark, recovered);
    progressListener.accept(persisted);
    return new StartState(persisted.index(), persisted.position(), continuity, false);
  }

  /**
   * Starts a history without uploads in the store or local progress. If compaction removed the log
   * from the initial upload start or the confirmed checkpoint on, e.g. on a restored partition or
   * when switching to log uploads after compaction, uploads start at the journal head as a new
   * non-contiguous range, so the next backup does not claim continuity with the compacted one.
   */
  private StartState freshStart(
      final UUID historyId,
      final long journalFirstIndex,
      final InitialUploadStart initialStart,
      final long freshStartIndex,
      final long confirmedCheckpointIndex,
      final boolean resetProgress) {
    if (!isPreHead(initialStart.uploadStartIndex(), journalFirstIndex)
        && !isPreHead(initialStart.confirmedCheckpointIndex(), journalFirstIndex)) {
      return new StartState(
          freshStartIndex - 1L, OptionalLong.empty(), Continuity.CONTIGUOUS, resetProgress);
    }
    final Continuity continuity =
        rememberContinuity(
            historyId,
            new Continuity.NonContiguous(journalFirstIndex).supersededBy(confirmedCheckpointIndex));
    if (!continuity.contiguous()) {
      LOG.warn(
          "Starting log uploads of partition {} at journal head {} as a new range, since compaction removed the log after the latest confirmed backup ({})",
          partitionId,
          journalFirstIndex,
          initialStart);
    }
    return new StartState(freshStartIndex - 1L, OptionalLong.empty(), continuity, resetProgress);
  }

  private static boolean isPreHead(final long index, final long journalFirstIndex) {
    return index > 0L && index < journalFirstIndex;
  }

  /**
   * Starts after a gap between what this history uploaded and the journal head. A retained
   * confirmed checkpoint supersedes the gap, as only the log after the latest confirmed backup must
   * be gap-free; otherwise the gap fails the upload unless {@link Options#allowGaps()}.
   */
  private StartState startAfterGap(
      final UUID historyId,
      final long expectedNextIndex,
      final long journalFirstIndex,
      final long freshStartIndex,
      final OptionalLong storeLastIndex,
      final boolean resetProgress,
      final long confirmedCheckpointIndex) {
    final Continuity continuity =
        new Continuity.NonContiguous(journalFirstIndex).supersededBy(confirmedCheckpointIndex);
    if (continuity.contiguous()) {
      final long startIndex = Math.min(freshStartIndex, confirmedCheckpointIndex);
      LOG.info(
          "Resuming log uploads on partition {} from index {} before confirmed backup checkpoint index {} (expected next index {}, journal starts at {})",
          partitionId,
          startIndex,
          confirmedCheckpointIndex,
          expectedNextIndex,
          journalFirstIndex);
      return new StartState(
          startIndex - 1L, OptionalLong.empty(), Continuity.CONTIGUOUS, resetProgress);
    }
    if (!options.allowGaps()) {
      // Only this uploader adds segments to the history, so the store tail stays stale while the
      // gap persists; the next runs must not list the whole history again to report it.
      staleStoreTail = new StaleStoreTail(historyId, storeLastIndex);
      throw new UploadGapException(expectedNextIndex, journalFirstIndex, storeLastIndex);
    }
    LOG.warn(
        "Detected log compaction gap on partition {} (expected next index {}, journal starts at {}, store tail {}); starting non-contiguous range",
        partitionId,
        expectedNextIndex,
        journalFirstIndex,
        storeLastIndex.isPresent() ? storeLastIndex.getAsLong() : "none");
    return new StartState(
        journalFirstIndex - 1L,
        OptionalLong.empty(),
        rememberContinuity(historyId, continuity),
        resetProgress);
  }

  /**
   * Returns the latest confirmed backup's checkpoint index if the journal still holds its entry, or
   * 0. Once compacted, the checkpoint index is a pre-head sentinel that may be past the real
   * checkpoint, and with it past a gap the checkpoint does not supersede.
   */
  private static long retainedCheckpointIndex(
      final long checkpointIndex, final long journalFirstIndex) {
    return checkpointIndex > 0L && checkpointIndex >= journalFirstIndex ? checkpointIndex : 0L;
  }

  /**
   * Returns the continuity of non-contiguous local progress up to {@code localIndex}: as this
   * uploader last resolved it or, once per history, from the store tail's marker. Without a marker,
   * the gap lies at or before {@code localIndex}.
   */
  private Continuity knownContinuity(
      final LogId logId,
      final UUID historyId,
      final long journalFirstIndex,
      final long localIndex) {
    if (knownContinuity != null && knownContinuity.historyId().equals(historyId)) {
      return knownContinuity.continuity();
    }
    final var sinceLocalIndex = new Continuity.NonContiguous(localIndex);
    return storeTailLookup
        .find(logId, historyId, journalFirstIndex - 1L)
        .map(tail -> continuityOf(tail, sinceLocalIndex))
        .orElse(sinceLocalIndex);
  }

  /**
   * Returns the continuity a store tail's non-contiguous marker records or, without a marker, the
   * {@code markerlessContinuity}: its uploader considered the log contiguous, but if local progress
   * knows of a gap without knowing which checkpoint superseded it, the gap still bounds it.
   */
  private static Continuity continuityOf(
      final StoreTail tail, final Continuity markerlessContinuity) {
    return tail.nonContiguousSince().isPresent()
        ? new Continuity.NonContiguous(tail.nonContiguousSince().getAsLong())
        : markerlessContinuity;
  }

  /**
   * Remembers the resolved continuity for the rest of this leadership, so a gap that a confirmed
   * checkpoint superseded stays superseded until the next upload persists it, even once compaction
   * removes the checkpoint entry.
   */
  private Continuity rememberContinuity(final UUID historyId, final Continuity continuity) {
    knownContinuity = new KnownContinuity(historyId, continuity);
    return continuity;
  }

  private void ensureHistoryManifest(final LogId logId, final HistoryInfo history) {
    final UUID historyId = history.historyId();
    if (historyId.equals(manifestVerifiedForHistory)) {
      return;
    }
    final String manifestKey = logId.historyManifestKey(historyId);
    if (objectStore.head(manifestKey).isEmpty()) {
      final byte[] json =
          HistoryManifest.root(historyId, partitionId, history.createdAt()).toJson();
      objectStore.put(manifestKey, json);
    }
    manifestVerifiedForHistory = historyId;
  }

  /**
   * Waits until the store replicated {@code segmentKey} and, unless this uploader already awaited
   * it, the history manifest. Recovery awaits the retained prefix separately.
   */
  private void awaitReplication(final LogId logId, final UUID historyId, final String segmentKey) {
    if (historyId.equals(manifestReplicatedForHistory)) {
      objectStore.awaitReplication(List.of(segmentKey));
      return;
    }
    objectStore.awaitReplication(List.of(logId.historyManifestKey(historyId), segmentKey));
    manifestReplicatedForHistory = historyId;
  }

  /**
   * Returns whether the reader, positioned at {@code index}, has an entry to read. A reader whose
   * segment compaction deleted after seeking has no next entry either, so running out of entries
   * only means the upload is caught up if the journal head has not moved past {@code index}.
   */
  static boolean hasEntryAt(final JournalReader reader, final long index) {
    if (reader.hasNext()) {
      return true;
    }
    final long firstIndex = reader.seekToFirst();
    if (firstIndex > index) {
      throw new JournalHeadMovedException(index, firstIndex);
    }
    // Compaction may have removed just the segment we finished, leaving index at the new head.
    return firstIndex == index && reader.hasNext();
  }

  /**
   * Where a partition starts uploading when neither {@link UploadProgress} nor the object store
   * holds uploads of its history, and which confirmed backup checkpoint the log before it belongs
   * to. Starting before the checkpoint, e.g. after the latest local snapshot, also uploads the log
   * a restore needs on top of that snapshot.
   *
   * @param uploadStartIndex the first index to upload, or 0 to start at the journal head
   * @param confirmedCheckpointIndex the index of the latest confirmed backup's checkpoint entry, a
   *     pre-head index if compaction already removed it, or 0 if there is no confirmed backup. A
   *     retained checkpoint entry supersedes earlier compaction gaps; a compacted one makes uploads
   *     start a new non-contiguous range at the journal head.
   * @param confirmedBackupPosition checkpoint position verified in the configured store, or 0
   */
  public record InitialUploadStart(
      long uploadStartIndex, long confirmedCheckpointIndex, long confirmedBackupPosition) {

    /** No confirmed backup: uploads start at the journal head. */
    public static final InitialUploadStart FROM_HEAD = new InitialUploadStart(0L, 0L);

    public InitialUploadStart(final long uploadStartIndex, final long confirmedCheckpointIndex) {
      this(uploadStartIndex, confirmedCheckpointIndex, 0L);
    }

    /** Starts uploading at the confirmed checkpoint {@code index} itself. */
    public static InitialUploadStart of(final long index) {
      return new InitialUploadStart(index, index);
    }
  }

  /** Immutable configuration for {@link LogUploader}. */
  public record Options(
      int maxObjectBytes, int maxFrameBytes, int spillThresholdBytes, boolean allowGaps) {

    public static final Options DEFAULT =
        new Options(
            DEFAULT_MAX_OBJECT_BYTES,
            DEFAULT_MAX_FRAME_BYTES,
            DEFAULT_SPILL_THRESHOLD_BYTES,
            false);

    public Options {
      if (maxObjectBytes <= 0) {
        throw new IllegalArgumentException(
            "Expected positive maxObjectBytes, got " + maxObjectBytes);
      }
      if (maxFrameBytes <= 0 || maxFrameBytes > BackupSegmentWriter.MAX_FRAME_BYTES_LIMIT) {
        throw new IllegalArgumentException("Invalid maxFrameBytes: " + maxFrameBytes);
      }
      if (spillThresholdBytes < 0) {
        throw new IllegalArgumentException(
            "Expected non-negative spillThresholdBytes, got " + spillThresholdBytes);
      }
    }

    public Options withAllowGaps(final boolean allowGaps) {
      return new Options(maxObjectBytes, maxFrameBytes, spillThresholdBytes, allowGaps);
    }

    public Options withMaxObjectBytes(final int maxObjectBytes) {
      return new Options(maxObjectBytes, maxFrameBytes, spillThresholdBytes, allowGaps);
    }

    public Options withMaxFrameBytes(final int maxFrameBytes) {
      return new Options(maxObjectBytes, maxFrameBytes, spillThresholdBytes, allowGaps);
    }

    public Options withSpillThresholdBytes(final int spillThresholdBytes) {
      return new Options(maxObjectBytes, maxFrameBytes, spillThresholdBytes, allowGaps);
    }
  }

  /** Explicit outcome of one {@link #uploadUpTo(long)} invocation. */
  public sealed interface UploadResult {
    /** The previous backup confirmed in this store when the upload began, or 0. */
    default long confirmedBackupPosition() {
      return 0L;
    }

    /** Deferred because {@link HistorySupplier#current()} has no cluster identity yet. */
    enum Deferred implements UploadResult {
      INSTANCE
    }

    /** Already caught up through {@code lastUploadedIndex}; no object-store PUTs issued. */
    record UpToDate(long lastUploadedIndex, long confirmedBackupPosition) implements UploadResult {
      public UpToDate(final long lastUploadedIndex) {
        this(lastUploadedIndex, 0L);
      }
    }

    /** Uploaded one or more {@code .seg} objects advancing progress to {@code position}. */
    record Uploaded(
        UploadedPosition position,
        int objectsWritten,
        long compressedBytes,
        long confirmedBackupPosition)
        implements UploadResult {}
  }

  /**
   * Checks the required range once, retaining only a replication batch and the last record
   * position. A contiguous cursor already covers its replicated prefix, which a migration must copy
   * in full. A recordless segment advances the index but supplies no new compaction position.
   */
  private final class RecoveryRange {
    private final List<String> batch = new ArrayList<>(REPLICATION_BATCH_SIZE);
    private final long startIndex;
    private final OptionalLong cursorPosition;
    private OptionalLong lastRecord = OptionalLong.empty();

    private RecoveryRange(final long freshStartIndex, final Optional<UploadedPosition> cursor) {
      startIndex = Math.max(freshStartIndex, cursor.map(p -> p.index() + 1L).orElse(0L));
      cursorPosition = cursor.map(UploadedPosition::position).orElse(OptionalLong.empty());
    }

    // A previous leader may have recovered a recordless tail after compaction. Its cursor is a
    // safe compaction bound, not necessarily the last record in this leader's retained journal.
    private OptionalLong provenPosition() {
      return lastRecord.isPresent() ? lastRecord : cursorPosition;
    }

    private boolean verify(
        final JournalReader reader,
        final LogId logId,
        final UUID historyId,
        final long journalFirstIndex,
        final StoreTail tail) {
      final var view = new BackupLogView(objectStore, Runnable::run);
      view.resolveLineage(logId, historyId, tail.index());
      manifestVerifiedForHistory = historyId;
      // Only deliberate gaps may shorten the range, and only when the operator allows them.
      final long from =
          options.allowGaps()
              ? Math.max(startIndex, tail.nonContiguousSince().orElse(0L))
              : startIndex;
      final long tailStart = tail.footer().indices().first();
      final boolean complete =
          from >= tailStart
              || view.forEachSegmentCovering(logId, historyId, from, tailStart - 1L, this::add);
      if (!complete) {
        // Still check the tail for an in-place restore before replaying across a hole.
        lastRecord = OptionalLong.empty();
      }
      include(tail.footer());
      ensureJournalHoldsStoreTail(
          reader,
          historyId,
          tail.index(),
          journalFirstIndex,
          this,
          complete ? Math.min(from, tailStart) : tailStart);
      if (complete) {
        awaitBatch();
        awaitReplication(logId, historyId, tail.segmentKey());
      }
      return complete;
    }

    private void include(final BackupSegmentFooter footer) {
      footer.positions().ifPresent(range -> lastRecord = OptionalLong.of(range.last()));
    }

    private void add(final BackupLogView.UploadedSegment segment) {
      include(segment.footer());
      batch.add(segment.key());
      if (batch.size() == REPLICATION_BATCH_SIZE) {
        awaitBatch();
      }
    }

    private void awaitBatch() {
      if (!batch.isEmpty()) {
        objectStore.awaitReplication(List.copyOf(batch));
        batch.clear();
      }
    }
  }

  private record StartState(
      long resumeAfterIndex,
      OptionalLong lastPosition,
      Continuity continuity,
      boolean requiresProgressReset) {}

  /** The resolved continuity of {@code historyId}'s uploads. */
  private record KnownContinuity(UUID historyId, Continuity continuity) {}

  /**
   * The last index of {@code historyId}'s store tail, which ended before the journal head when the
   * previous run failed on the gap after it, or empty if the store held no segment of it.
   */
  private record StaleStoreTail(UUID historyId, OptionalLong lastIndex) {}

  /**
   * Whether the uploaded log is gap-free since the latest confirmed backup checkpoint ({@link
   * UploadedPosition#contiguous()}).
   */
  private sealed interface Continuity {
    Continuity CONTIGUOUS = new Contiguous();

    boolean contiguous();

    /**
     * Returns {@link #CONTIGUOUS} if a confirmed backup checkpoint at {@code
     * confirmedCheckpointIndex} lies at or after the first index uploaded after the gap, as only
     * the log after the latest confirmed backup must be gap-free; otherwise this.
     */
    Continuity supersededBy(long confirmedCheckpointIndex);

    record Contiguous() implements Continuity {
      @Override
      public boolean contiguous() {
        return true;
      }

      @Override
      public Continuity supersededBy(final long confirmedCheckpointIndex) {
        return this;
      }
    }

    /**
     * @param sinceIndex the first index uploaded after the most recent gap, or a later index if
     *     only that is known to bound it; a confirmed checkpoint at or after it supersedes the gap
     */
    record NonContiguous(long sinceIndex) implements Continuity {

      @Override
      public boolean contiguous() {
        return false;
      }

      @Override
      public Continuity supersededBy(final long confirmedCheckpointIndex) {
        return confirmedCheckpointIndex >= sinceIndex ? CONTIGUOUS : this;
      }
    }
  }
}
