/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RaftEntryReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.agrona.concurrent.UnsafeBuffer;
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
 *   <li>Defers silently until {@link HistorySupplier#current()} resolves a non-blank cluster ID.
 *   <li>Idempotently ensures {@code {cluster}/{tenant}/histories/{history}/{partition}.json} exists
 *       before uploading the first segment of a history.
 *   <li>Skips empty/no-op uploads when no committed entries exist beyond the latest uploaded index.
 *   <li>Checks {@link ObjectStore} for the true latest uploaded index before declaring an {@link
 *       UploadGapException} so a new leader that caught up via Raft snapshot transfer while missing
 *       {@link UploadProgress} broadcasts resumes seamlessly without false gaps.
 *   <li>Advances {@link UploadProgress} to an uploaded or recovered segment only once {@link
 *       ObjectStore#awaitReplication} confirms it and its history manifest, so compaction never
 *       releases the only copy of entries the store has not replicated yet.
 *   <li>Compresses each frame inside one {@link BackupCompressor#compress} call, never across
 *       journal reads or object-store network I/O, so a broker-wide compression permit and a native
 *       zstd frame are only held while that frame is encoded into local staging. Staged segments
 *       spill to {@code scratchDirectory} above {@link Options#spillThresholdBytes()}, so heap and
 *       native zstd memory stay bounded during outage catch-up.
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
   * Optional metadata key persisted in a segment's metadata block when the segment belongs to a
   * history that resumed across a log-compaction gap ({@link Options#allowGaps()}). Its value is
   * the first index uploaded after the gap, or a later index bounding it, as 8 big-endian bytes.
   * Preserving this marker lets store-tail recovery retain {@code contiguous = false} without
   * scanning the entire history, and tell whether a newer confirmed backup checkpoint supersedes
   * the gap.
   */
  static final int METADATA_KEY_NON_CONTIGUOUS = 0x7001;

  /**
   * Fixed entry header written by {@link BackupSegmentWriter} before each serialized {@code
   * RecordData} inside a zstd frame. Used so each frame batch reaches {@code maxFrameBytes} on the
   * exact same entry as {@link BackupSegmentWriter}, guaranteeing no active zstd frame stays open
   * after a {@link BackupCompressor#compress} call returns.
   */
  private static final int ENTRY_FRAME_OVERHEAD_BYTES = BackupSegmentWriter.ENTRY_HEADER_LENGTH;

  private static final int LIST_PAGE_SIZE = 1000;

  /**
   * How often one {@link #uploadUpTo(long)} call resolves the upload start again after the journal
   * head moved past the next index to upload. Moving it requires compaction beyond the upload
   * progress, so repeated moves within one call are not expected.
   */
  private static final int MAX_UPLOAD_ATTEMPTS_PER_RUN = 3;

  /** The highest random suffix of a segment key, so its key sorts last among those of its index. */
  private static final String LAST_SEGMENT_KEY_RAND = "ffffffffffff";

  private static final int MAX_LAG_TIMESTAMP_SCAN_ENTRIES = 64;
  private static final Logger LOG = LoggerFactory.getLogger(LogUploader.class);

  private final int partitionId;
  private final ObjectStore objectStore;
  private final Supplier<JournalReader> readerSupplier;
  private final UploadProgress uploadProgress;
  private final Consumer<UploadedPosition> progressListener;
  private final HistorySupplier historySupplier;
  private final Supplier<InitialUploadStart> initialStartSupplier;
  private final BackupCompressor compressor;
  private final Path scratchDirectory;
  private final LogUploadMetrics metrics;
  private final Options options;
  private final int listPageSize;

  private final ReentrantLock uploadLock = new ReentrantLock();
  private @Nullable UUID manifestVerifiedForHistory;
  private @Nullable UUID manifestReplicatedForHistory;
  private @Nullable KnownContinuity knownContinuity;

  public LogUploader(
      final int partitionId,
      final ObjectStore objectStore,
      final Supplier<JournalReader> readerSupplier,
      final UploadProgress uploadProgress,
      final Consumer<UploadedPosition> progressListener,
      final HistorySupplier historySupplier,
      final LongSupplier initialStartIndexSupplier,
      final BackupCompressor compressor,
      final Path scratchDirectory,
      final LogUploadMetrics metrics,
      final Options options) {
    this(
        partitionId,
        objectStore,
        readerSupplier,
        uploadProgress,
        progressListener,
        historySupplier,
        initialStartOf(initialStartIndexSupplier),
        compressor,
        scratchDirectory,
        metrics,
        options);
  }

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
      final Options options) {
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
      final int listPageSize) {
    if (partitionId < 0) {
      throw new IllegalArgumentException("Expected non-negative partitionId, got " + partitionId);
    }
    if (listPageSize <= 0) {
      throw new IllegalArgumentException("Expected positive listPageSize, got " + listPageSize);
    }
    this.partitionId = partitionId;
    this.objectStore = Objects.requireNonNull(objectStore, "objectStore");
    this.readerSupplier = Objects.requireNonNull(readerSupplier, "readerSupplier");
    this.uploadProgress = Objects.requireNonNull(uploadProgress, "uploadProgress");
    this.progressListener = Objects.requireNonNull(progressListener, "progressListener");
    this.historySupplier = Objects.requireNonNull(historySupplier, "historySupplier");
    this.initialStartSupplier =
        Objects.requireNonNull(initialStartSupplier, "initialStartSupplier");
    this.compressor = Objects.requireNonNull(compressor, "compressor");
    this.scratchDirectory = Objects.requireNonNull(scratchDirectory, "scratchDirectory");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.options = Objects.requireNonNull(options, "options");
    this.listPageSize = listPageSize;
  }

  private static Supplier<InitialUploadStart> initialStartOf(
      final LongSupplier initialStartIndexSupplier) {
    Objects.requireNonNull(initialStartIndexSupplier, "initialStartIndexSupplier");
    return () -> InitialUploadStart.of(initialStartIndexSupplier.getAsLong());
  }

  /**
   * Uploads committed journal entries up to {@code targetIndex} (inclusive), cutting {@code .seg}
   * objects at {@link Options#maxObjectBytes()} raw bytes and advancing {@link UploadProgress}
   * after each uploaded object.
   *
   * <p>Serialized per partition via an internal lock so periodic ticks and on-demand backup catchup
   * never race. A caller waiting for another upload to finish stops waiting when interrupted.
   *
   * @throws UncheckedIOException wrapping an {@link InterruptedIOException} if the calling thread
   *     is interrupted, with its interrupt flag kept set
   */
  public UploadResult uploadUpTo(final long targetIndex) {
    if (targetIndex < 0L) {
      throw new IllegalArgumentException("Expected non-negative targetIndex, got " + targetIndex);
    }
    lockUploadInterruptibly();
    try {
      return uploadUpToLocked(targetIndex);
    } finally {
      uploadLock.unlock();
    }
  }

  private void lockUploadInterruptibly() {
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
  }

  private UploadResult uploadUpToLocked(final long targetIndex) {
    for (int attempt = 1; ; attempt++) {
      try {
        return attemptUpload(targetIndex);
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
  }

  private UploadResult attemptUpload(final long targetIndex) {
    final var historyOpt = historySupplier.current();
    if (historyOpt.isEmpty()) {
      updateDeferredMetrics(targetIndex);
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
      final var raftEntryReader = new RaftEntryReader();
      // Resolve the initial start before reading the journal head: a checkpoint index resolved
      // to the pre-head sentinel is then always below the head, so only a retained checkpoint
      // entry can be at or after it (see confirmedCheckpointIndex).
      final InitialUploadStart initialStart = initialStart();
      final long journalFirstIndex = reader.seekToFirst();
      final boolean journalHasEntries = reader.hasNext();
      final var lagProbe =
          new LagProbe(reader, raftEntryReader, journalFirstIndex, initialStart, targetIndex);

      // Publish lag and upload-held bytes from local progress before performing any store I/O so
      // an initial outage immediately reflects the committed backlog and its true record age.
      lagProbe.recordFromLocalProgress(
          uploadProgress.current().filter(p -> p.historyId().equals(historyId.toString())));

      if (!journalHasEntries
          && journalFirstIndex <= 1L
          && uploadProgress.current().isEmpty()
          && initialStart.uploadStartIndex() <= 1L) {
        return new UploadResult.UpToDate(0L);
      }

      final StartState start =
          resolveStartState(logId, historyId, journalFirstIndex, initialStart, clearWatermark);
      final long nextIndexToUpload = start.resumeAfterIndex() + 1L;
      // Refine lag and held metrics after resolving start state (e.g. after store recovery).
      lagProbe.record(nextIndexToUpload, start.lastPosition());
      seekExactly(reader, nextIndexToUpload);
      if (!journalHasEntries
          || nextIndexToUpload > targetIndex
          || !hasEntryAt(reader, nextIndexToUpload)
          || reader.getNextIndex() > targetIndex) {
        return new UploadResult.UpToDate(start.resumeAfterIndex());
      }

      ensureHistoryManifest(logId, history);

      long lastUploadedIndex = start.resumeAfterIndex();
      OptionalLong lastPosition = start.lastPosition();
      final Continuity continuity = start.continuity();
      final boolean contiguous = continuity.contiguous();
      boolean resetProgress = start.requiresHistoryReset();
      int objectsWritten = 0;
      long totalCompressedBytes = 0L;
      UploadedPosition latestUploaded = null;

      while (hasEntryAt(reader, lastUploadedIndex + 1L) && reader.getNextIndex() <= targetIndex) {
        final ChunkResult chunk =
            stageAndUploadChunk(
                reader,
                lastUploadedIndex + 1L,
                targetIndex,
                logId,
                historyId,
                continuity,
                raftEntryReader);
        final BackupSegmentFooter footer = chunk.footer();
        awaitReplication(logId, historyId, chunk.key());

        lastUploadedIndex = footer.indices().last();
        if (footer.positions().isPresent()) {
          lastPosition = OptionalLong.of(footer.positions().get().last());
        }
        final var updated =
            new UploadedPosition(historyId.toString(), lastUploadedIndex, lastPosition, contiguous);
        final boolean accepted;
        if (resetProgress) {
          accepted = uploadProgress.resetIfClearedAt(updated, clearWatermark);
          resetProgress = false;
        } else {
          accepted = uploadProgress.advanceIfClearedAt(updated, clearWatermark);
        }
        if (!accepted) {
          ensureNotClearedSince(clearWatermark);
        }
        // Report what UploadProgress persisted rather than the update itself: advancing over
        // recordless entries keeps the previously uploaded position, and an ignored update keeps
        // the previous progress entirely.
        if (accepted) {
          latestUploaded = persistedProgress(historyId, clearWatermark, updated);
          lastPosition = latestUploaded.position();
          progressListener.accept(latestUploaded);
        } else {
          latestUploaded =
              uploadProgress
                  .current()
                  .filter(p -> p.historyId().equals(historyId.toString()))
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
        totalCompressedBytes += chunk.compressedBytes();
        metrics.recordUploaded(chunk.compressedBytes(), footer.latestRecordTimestamp());
        seekExactly(reader, lastUploadedIndex + 1L);
      }

      // Measure lag once per run rather than per object: each measurement walks the journal from
      // the next index to upload, so per-object measurements would grow quadratically with the
      // catch-up backlog.
      lagProbe.record(lastUploadedIndex + 1L, lastPosition);
      if (latestUploaded == null) {
        return new UploadResult.UpToDate(lastUploadedIndex);
      }
      return new UploadResult.Uploaded(latestUploaded, objectsWritten, totalCompressedBytes);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to upload backup log for partition " + partitionId, e);
    }
  }

  /**
   * Drops progress of another history as soon as {@code historyId} is active. That progress does
   * not cover this history's log, so it must not cap compaction until this history uploads, e.g.
   * during idle runs or while the store is unreachable.
   */
  private void dropProgressOfOtherHistory(final UUID historyId, final long clearWatermark) {
    final String activeHistoryId = historyId.toString();
    final var otherHistory =
        uploadProgress.current().filter(p -> !p.historyId().equals(activeHistoryId));
    if (otherHistory.isPresent()
        && uploadProgress.clearIfMismatchedHistoryAndClearedAt(activeHistoryId, clearWatermark)) {
      LOG.info(
          "Dropped upload progress {} of partition {} on switching to history {}",
          otherHistory.get(),
          partitionId,
          historyId);
    }
  }

  /**
   * Fails this run if a clear raised {@link UploadProgress#clearedAtPosition()} past {@code
   * clearWatermark}: what it uploaded before belongs to the cleared progress, so the next run has
   * to resolve its start again.
   */
  private void ensureNotClearedSince(final long clearWatermark) {
    final long clearedAtPosition = uploadProgress.clearedAtPosition();
    if (clearedAtPosition != clearWatermark) {
      throw new IllegalStateException(
          "Upload progress of partition %d was cleared at position %d while uploading"
              .formatted(partitionId, clearedAtPosition));
    }
  }

  /**
   * Returns the progress of {@code historyId} that {@link UploadProgress} holds right after it
   * accepted {@code update}. A clear or a history switch right after the update drops what was
   * recorded, so this run must neither broadcast nor resume from {@code update} and fails instead.
   */
  private UploadedPosition persistedProgress(
      final UUID historyId, final long clearWatermark, final UploadedPosition update) {
    final var persisted =
        uploadProgress.current().filter(p -> p.historyId().equals(historyId.toString()));
    ensureNotClearedSince(clearWatermark);
    return persisted.orElseThrow(
        () ->
            new IllegalStateException(
                "Upload progress of partition %d no longer holds %s right after recording it"
                    .formatted(partitionId, update)));
  }

  private void updateDeferredMetrics(final long targetIndex) {
    try (final JournalReader reader = readerSupplier.get()) {
      final long journalFirstIndex = reader.seekToFirst();
      // The history is unknown while deferred, so any local progress is the best lag estimate.
      new LagProbe(reader, new RaftEntryReader(), journalFirstIndex, initialStart(), targetIndex)
          .recordFromLocalProgress(uploadProgress.current());
    } catch (final RuntimeException e) {
      LOG.debug("Failed to refresh deferred upload lag metrics on partition {}", partitionId, e);
    }
  }

  private InitialUploadStart initialStart() {
    return Objects.requireNonNull(initialStartSupplier.get(), "initialStart");
  }

  private StartState resolveStartState(
      final LogId logId,
      final UUID historyId,
      final long journalFirstIndex,
      final InitialUploadStart initialStart,
      final long clearWatermark) {
    final long uploadStartIndex = initialStart.uploadStartIndex();
    final long confirmedCheckpointIndex =
        confirmedCheckpointIndex(initialStart.confirmedCheckpointIndex(), journalFirstIndex);
    // Where uploads start when this history has no uploads yet; never before the journal head.
    final long freshStartIndex = Math.max(journalFirstIndex, uploadStartIndex);
    final var anyLocal = uploadProgress.current();
    final var local = anyLocal.filter(p -> p.historyId().equals(historyId.toString()));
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

    // Local progress is missing, belongs to another history, or lags behind journal compaction
    // (e.g. Raft snapshot transfer while missing UploadProgress broadcasts). Verify the object
    // store before declaring a gap.
    final boolean switchingHistory = anyLocal.isPresent() && local.isEmpty();
    final Continuity markerlessContinuity =
        local.isPresent() && !local.get().contiguous()
            ? new Continuity.NonContiguous(local.get().index())
            : Continuity.CONTIGUOUS;
    final var storeLatest =
        findLatestUploadedInStore(logId, historyId, journalFirstIndex, markerlessContinuity);
    if (storeLatest.isPresent() && storeLatest.get().index() >= journalFirstIndex - 1L) {
      final var storeTail = storeLatest.get();
      awaitReplication(logId, historyId, storeTail.segmentKey());
      final Continuity continuity =
          rememberContinuity(
              historyId, storeTail.continuity().supersededBy(confirmedCheckpointIndex));
      final var recovered =
          new UploadedPosition(
              historyId.toString(),
              storeTail.index(),
              storeTail.position(),
              continuity.contiguous());
      LOG.info(
          "Recovered upload progress from object store on partition {} (local index {} -> store index {})",
          partitionId,
          local.isPresent() ? local.get().index() : "none",
          recovered.index());
      final boolean recorded =
          switchingHistory
              ? uploadProgress.resetIfClearedAt(recovered, clearWatermark)
              : uploadProgress.advanceIfClearedAt(recovered, clearWatermark);
      if (!recorded) {
        ensureNotClearedSince(clearWatermark);
        // Resuming from the store tail would skip what this progress does not cover; let the next
        // run resolve the start again.
        throw new IllegalStateException(
            "Upload progress of partition %d ignored %s recovered from the object store"
                .formatted(partitionId, recovered));
      }
      // Resume from what UploadProgress persisted: recovering a recordless store tail keeps the
      // previously uploaded record position.
      final var persisted = persistedProgress(historyId, clearWatermark, recovered);
      progressListener.accept(persisted);
      return new StartState(persisted.index(), persisted.position(), continuity, false);
    }

    if (storeLatest.isPresent()) {
      final long storeIndex = storeLatest.get().index();
      // If uploads were previously disabled (clearing local progress) and a newer confirmed backup
      // checkpoint is still retained in the journal, restart from the initial upload start. The
      // gap after the stale store tail lies before that checkpoint, so uploads from it on are
      // contiguous.
      if (local.isEmpty() && confirmedCheckpointIndex >= freshStartIndex) {
        LOG.info(
            "Resuming log uploads on partition {} from index {} before newer confirmed backup checkpoint index {} (stale store tail was {}, journal starts at {})",
            partitionId,
            freshStartIndex,
            confirmedCheckpointIndex,
            storeIndex,
            journalFirstIndex);
        return new StartState(
            freshStartIndex - 1L, OptionalLong.empty(), Continuity.CONTIGUOUS, switchingHistory);
      }
      return handleVerifiedGap(
          historyId,
          storeIndex + 1L,
          journalFirstIndex,
          OptionalLong.of(storeIndex),
          switchingHistory,
          confirmedCheckpointIndex);
    }

    if (local.isPresent()) {
      return handleVerifiedGap(
          historyId,
          local.get().index() + 1L,
          journalFirstIndex,
          OptionalLong.empty(),
          switchingHistory,
          confirmedCheckpointIndex);
    }

    // No segments exist in this history yet; start at the initial upload start index (or
    // journalFirstIndex when no prior backup exists). If compaction already removed entries from it
    // on that no retained confirmed checkpoint supersedes, surface the gap instead of silently
    // skipping it.
    if (uploadStartIndex > 0L
        && uploadStartIndex < journalFirstIndex
        && confirmedCheckpointIndex < journalFirstIndex) {
      return handleVerifiedGap(
          historyId,
          uploadStartIndex,
          journalFirstIndex,
          OptionalLong.empty(),
          switchingHistory,
          confirmedCheckpointIndex);
    }
    return new StartState(
        freshStartIndex - 1L, OptionalLong.empty(), Continuity.CONTIGUOUS, switchingHistory);
  }

  private StartState handleVerifiedGap(
      final UUID historyId,
      final long expectedNextIndex,
      final long journalFirstIndex,
      final OptionalLong storeLastIndex,
      final boolean switchingHistory,
      final long confirmedCheckpointIndex) {
    if (!options.allowGaps()) {
      throw new UploadGapException(expectedNextIndex, journalFirstIndex, storeLastIndex);
    }
    LOG.warn(
        "Detected log compaction gap on partition {} (expected next index {}, journal starts at {}, store tail {}); starting non-contiguous range",
        partitionId,
        expectedNextIndex,
        journalFirstIndex,
        storeLastIndex.isPresent() ? storeLastIndex.getAsLong() : "none");
    final Continuity continuity =
        rememberContinuity(
            historyId,
            new Continuity.NonContiguous(journalFirstIndex).supersededBy(confirmedCheckpointIndex));
    return new StartState(
        journalFirstIndex - 1L, OptionalLong.empty(), continuity, switchingHistory);
  }

  /**
   * Returns the latest confirmed backup's checkpoint index if the journal still holds its entry, or
   * 0. Only a retained checkpoint entry is trusted: once compacted, the checkpoint index is a
   * pre-head sentinel that may be past the real checkpoint, and with it past a gap the checkpoint
   * does not supersede.
   */
  private static long confirmedCheckpointIndex(
      final long checkpointIndex, final long journalFirstIndex) {
    return checkpointIndex > 0L && checkpointIndex >= journalFirstIndex ? checkpointIndex : 0L;
  }

  /**
   * Returns the continuity of non-contiguous local progress up to {@code localIndex}: as this
   * uploader last resolved it or, once per history, from the store tail's marker, which records
   * since which index it is non-contiguous. Without a marker, the gap lies at or before {@code
   * localIndex}, so a confirmed checkpoint from there on supersedes it.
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
    return findLatestUploadedInStore(logId, historyId, journalFirstIndex, sinceLocalIndex)
        .map(StoreTail::continuity)
        .orElse(sinceLocalIndex);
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

  /**
   * Finds the latest uploaded position in the store, listing only segments that end at or after
   * {@code journalFirstIndex - 1} first: only those let uploads resume without a gap, so a failover
   * on a long-lived history does not list its whole past. Falls back to listing the whole history
   * if that finds no segment (to report the gap against the true store tail) or only segments
   * without records (to look further back for the uploaded position).
   *
   * @param markerlessContinuity the continuity of a tail without a non-contiguous marker. Its
   *     writer considered the log contiguous, but if local progress knows of a gap without knowing
   *     which checkpoint superseded it, a checkpoint at or after the gap's bound must supersede it.
   */
  private Optional<StoreTail> findLatestUploadedInStore(
      final LogId logId,
      final UUID historyId,
      final long journalFirstIndex,
      final Continuity markerlessContinuity) {
    if (journalFirstIndex >= 2L) {
      // Sorts after every key of a segment ending at journalFirstIndex - 2, and before every key
      // of a segment ending at journalFirstIndex - 1.
      final String startAfter =
          new BackupSegmentKey(logId, historyId, journalFirstIndex - 2L, LAST_SEGMENT_KEY_RAND)
              .key();
      final var bounded =
          findLatestUploadedInStore(logId, historyId, startAfter, markerlessContinuity);
      if (bounded.isPresent() && bounded.get().position().isPresent()) {
        return bounded;
      }
    }
    return findLatestUploadedInStore(logId, historyId, null, markerlessContinuity);
  }

  private Optional<StoreTail> findLatestUploadedInStore(
      final LogId logId,
      final UUID historyId,
      final @Nullable String firstStartAfter,
      final Continuity markerlessContinuity) {
    final String prefix = logId.segmentsPrefix(historyId);
    // Record only one pagination cursor per page (1000 objects) and retain only the current page's
    // matching descriptors so heap stays O(LIST_PAGE_SIZE) even for long-lived histories.
    final List<@Nullable String> pageStartAfters = new ArrayList<>();
    List<ListedSegment> currentPage = List.of();
    String startAfter = firstStartAfter;
    while (true) {
      final List<StoredObject> page = objectStore.list(prefix, startAfter, listPageSize);
      if (page.isEmpty()) {
        break;
      }
      final List<ListedSegment> matched = extractMatchingSegments(page, logId, historyId);
      if (!matched.isEmpty()) {
        pageStartAfters.add(startAfter);
        currentPage = matched;
      }
      if (page.size() < listPageSize) {
        break;
      }
      startAfter = page.getLast().key();
    }
    if (pageStartAfters.isEmpty()) {
      return Optional.empty();
    }

    // Walk backward page by page (starting from the already-loaded tail page) to locate the
    // highest-indexed valid decodable tail segment and, if recordless, continue backward without
    // a fixed lookback cap until a record position is found.
    BackupSegment tailSegment = null;
    String tailSegmentKey = null;
    OptionalLong latestPosition = OptionalLong.empty();
    for (int pageIdx = pageStartAfters.size() - 1; pageIdx >= 0; pageIdx--) {
      final List<ListedSegment> pageSegments =
          pageIdx == pageStartAfters.size() - 1
              ? currentPage
              : extractMatchingSegments(
                  objectStore.list(prefix, pageStartAfters.get(pageIdx), listPageSize),
                  logId,
                  historyId);
      for (int i = pageSegments.size() - 1; i >= 0; i--) {
        // Lookback candidates are validated like the tail, so a corrupt segment or one of another
        // log can never supply the recovered position.
        final var opened = openValidatedSegment(pageSegments.get(i), logId, historyId);
        if (opened.isEmpty()) {
          continue;
        }
        if (tailSegment == null) {
          tailSegment = opened.get();
          tailSegmentKey = pageSegments.get(i).object().key();
        }
        final var positions = opened.get().footer().positions();
        if (positions.isPresent()) {
          latestPosition = OptionalLong.of(positions.get().last());
          break;
        }
      }
      if (tailSegment != null && latestPosition.isPresent()) {
        break;
      }
    }
    if (tailSegment == null || tailSegmentKey == null) {
      return Optional.empty();
    }

    final long latestIndex = tailSegment.footer().indices().last();
    final byte[] marker = tailSegment.metadata().unknown().get(METADATA_KEY_NON_CONTIGUOUS);
    // A marker without a valid index still bounds the gap by the segment it marks.
    final Continuity continuity =
        marker != null
            ? Continuity.NonContiguous.decode(marker, latestIndex)
            : markerlessContinuity;
    return Optional.of(new StoreTail(tailSegmentKey, latestIndex, latestPosition, continuity));
  }

  private static List<ListedSegment> extractMatchingSegments(
      final List<StoredObject> page, final LogId logId, final UUID historyId) {
    final List<ListedSegment> matched = new ArrayList<>();
    for (final StoredObject obj : page) {
      final var parsed = BackupSegmentKey.tryParse(obj.key());
      if (parsed.isPresent()
          && parsed.get().logId().equals(logId)
          && parsed.get().historyId().equals(historyId)) {
        matched.add(new ListedSegment(parsed.get(), obj));
      }
    }
    return matched;
  }

  private Optional<BackupSegment> openValidatedSegment(
      final ListedSegment segment, final LogId expectedLogId, final UUID expectedHistoryId) {
    final StoredObject obj = segment.object();
    if (obj.size() < BackupSegmentFooter.LENGTH) {
      LOG.warn("Ignoring truncated segment '{}' ({} bytes)", obj.key(), obj.size());
      return Optional.empty();
    }
    try {
      final var opened =
          BackupSegment.open(
              obj.size(),
              (offset, length) ->
                  objectStore
                      .getRange(obj.key(), offset, Math.toIntExact(length))
                      .orElseThrow(
                          () ->
                              new BackupSegmentException.Corrupt(
                                  "Object disappeared while reading " + obj.key())));
      final var footer = opened.footer();
      if (!footer.historyId().equals(expectedHistoryId)
          || footer.indices().last() != segment.key().lastIndex()
          || !opened.metadata().logId().equals(expectedLogId)) {
        LOG.warn(
            "Ignoring segment '{}' whose metadata/footer does not match key (footer history={}, lastIndex={}, logId={})",
            obj.key(),
            footer.historyId(),
            footer.indices().last(),
            opened.metadata().logId());
        return Optional.empty();
      }
      return Optional.of(opened);
    } catch (final IOException e) {
      LOG.warn("Ignoring unreadable segment '{}'", obj.key(), e);
      return Optional.empty();
    }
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
   * it, the history manifest. Each segment is awaited before the next one is uploaded, so awaiting
   * a recovered store tail also covers the segments before it.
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
   * Seeks to {@code index}, failing if the journal no longer holds it because compaction or a reset
   * moved its head past it after the upload start was resolved. Uploading from the new head would
   * silently skip the entries in between while still advancing the progress as contiguous.
   */
  private static void seekExactly(final JournalReader reader, final long index) {
    final long nextIndex = reader.seek(index);
    if (nextIndex > index) {
      throw new JournalHeadMovedException(index, nextIndex);
    }
  }

  /**
   * Returns whether the reader, positioned at {@code index}, has an entry to read. A reader whose
   * segment compaction deleted after seeking has no next entry either, so running out of entries
   * only means the upload is caught up if the journal head has not moved past {@code index}.
   */
  private static boolean hasEntryAt(final JournalReader reader, final long index) {
    if (reader.hasNext()) {
      return true;
    }
    final long firstIndex = reader.seekToFirst();
    if (firstIndex > index) {
      throw new JournalHeadMovedException(index, firstIndex);
    }
    return false;
  }

  private ChunkResult stageAndUploadChunk(
      final JournalReader reader,
      final long firstIndex,
      final long targetIndex,
      final LogId logId,
      final UUID historyId,
      final Continuity continuity,
      final RaftEntryReader raftEntryReader)
      throws IOException {
    var writerOptions =
        BackupSegmentWriter.Options.DEFAULT
            .withLevel(BackupSegmentLevel.BROKER)
            .withMaxFrameBytes(options.maxFrameBytes());
    if (continuity instanceof final Continuity.NonContiguous nonContiguous) {
      writerOptions =
          writerOptions.withExtraMetadata(
              Map.of(METADATA_KEY_NON_CONTIGUOUS, nonContiguous.encode()));
    }

    try (final var staging = new StagingBuffer(scratchDirectory, options.spillThresholdBytes());
        final var writer = BackupSegmentWriter.open(staging, logId, historyId, writerOptions)) {
      final BackupSegmentFooter footer =
          writeChunkFrames(reader, firstIndex, targetIndex, writer, raftEntryReader);
      final String key = BackupSegmentKey.random(logId, historyId, footer.indices().last()).key();
      staging.uploadTo(objectStore, key);
      return new ChunkResult(key, footer, staging.size());
    }
  }

  private BackupSegmentFooter writeChunkFrames(
      final JournalReader reader,
      final long firstIndex,
      final long targetIndex,
      final BackupSegmentWriter writer,
      final RaftEntryReader raftEntryReader)
      throws IOException {
    final List<BufferedEntry> frameBatch = new ArrayList<>();
    final List<BufferedEntry> trailingNonApp = new ArrayList<>();
    long batchEncodedBytes = 0L;
    long objectRawBytes = 0L;
    boolean sawApplicationEntry = false;
    final long hardObjectCap = Math.max(options.maxObjectBytes(), options.maxObjectBytes() * 2L);
    long expectedIndex = firstIndex;

    while (reader.hasNext() && reader.getNextIndex() <= targetIndex) {
      final JournalRecord record = reader.next();
      if (record.index() != expectedIndex) {
        // The reader skipped entries, e.g. because compaction removed them while reading.
        throw new JournalHeadMovedException(expectedIndex, record.index());
      }
      expectedIndex++;
      final var serialized = record.serializedRecord();
      final int serializedLen = serialized.capacity();
      final byte[] copy = new byte[serializedLen];
      serialized.getBytes(0, copy);
      final boolean isApplication = isApplicationEntry(record, raftEntryReader);
      final var buffered = new BufferedEntry(record.index(), new UnsafeBuffer(copy));

      if (sawApplicationEntry && !isApplication) {
        // Hold non-application entries that follow an application entry aside until either another
        // application entry arrives (so they stay internal to this segment) or the segment finishes
        // at the last application entry (seeking back so trailing entries become their own
        // recordless segment).
        trailingNonApp.add(buffered);
        objectRawBytes += serializedLen;
      } else {
        if (!trailingNonApp.isEmpty()) {
          for (final BufferedEntry held : trailingNonApp) {
            frameBatch.add(held);
            batchEncodedBytes +=
                (long) ENTRY_FRAME_OVERHEAD_BYTES + held.serializedRecord().capacity();
            if (batchEncodedBytes >= options.maxFrameBytes()) {
              compressBatch(writer, frameBatch, false);
              frameBatch.clear();
              batchEncodedBytes = 0L;
            }
          }
          trailingNonApp.clear();
        }
        frameBatch.add(buffered);
        batchEncodedBytes += (long) ENTRY_FRAME_OVERHEAD_BYTES + serializedLen;
        objectRawBytes += serializedLen;
        sawApplicationEntry |= isApplication;
      }

      final boolean reachedEnd = !reader.hasNext() || reader.getNextIndex() > targetIndex;
      final boolean reachedSizeCap = objectRawBytes >= options.maxObjectBytes();
      final boolean objectDone =
          reachedEnd
              || (reachedSizeCap && (isApplication || !sawApplicationEntry))
              || objectRawBytes >= hardObjectCap;

      if (objectDone) {
        if (!trailingNonApp.isEmpty()) {
          final long firstTrailingIndex = trailingNonApp.getFirst().index();
          trailingNonApp.clear();
          seekExactly(reader, firstTrailingIndex);
        }
        return Objects.requireNonNull(compressBatch(writer, frameBatch, true));
      }

      if (batchEncodedBytes >= options.maxFrameBytes()) {
        compressBatch(writer, frameBatch, false);
        frameBatch.clear();
        batchEncodedBytes = 0L;
      }
    }

    throw new IllegalStateException(
        "Chunk upload entered without any readable committed entries up to index " + targetIndex);
  }

  /**
   * Encodes {@code batch} into the writer on a {@link BackupCompressor} worker. The batch reaches
   * {@link Options#maxFrameBytes()} on its last entry (or finishes the object), so the frame opened
   * by this call is also closed by it and no native zstd frame outlives the compression permit.
   */
  private @Nullable BackupSegmentFooter compressBatch(
      final BackupSegmentWriter writer, final List<BufferedEntry> batch, final boolean finishObject)
      throws IOException {
    return compressor.compress(
        () -> {
          for (final BufferedEntry entry : batch) {
            writer.append(entry.serializedRecord());
          }
          return finishObject ? writer.finish() : null;
        });
  }

  private static boolean isApplicationEntry(
      final JournalRecord record, final RaftEntryReader reader) {
    final var entry = reader.read(record.data());
    return entry instanceof RaftEntry.Application;
  }

  /**
   * Measures upload lag and upload-held journal bytes for one upload run. Both only count records
   * up to the run's {@code targetIndex}, so records past it, e.g. uncommitted ones, never inflate
   * lag bytes or keep the lag age growing once everything up to {@code targetIndex} is uploaded.
   */
  private final class LagProbe {
    private final JournalReader reader;
    private final RaftEntryReader raftEntryReader;
    private final long journalFirstIndex;
    private final InitialUploadStart initialStart;
    private final long targetIndex;

    private LagProbe(
        final JournalReader reader,
        final RaftEntryReader raftEntryReader,
        final long journalFirstIndex,
        final InitialUploadStart initialStart,
        final long targetIndex) {
      this.reader = reader;
      this.raftEntryReader = raftEntryReader;
      this.journalFirstIndex = journalFirstIndex;
      this.initialStart = initialStart;
      this.targetIndex = targetIndex;
    }

    /**
     * Records lag and held bytes from {@code localProgress}, or from the initial upload start (or
     * journal head) when no applicable local progress exists.
     */
    private void recordFromLocalProgress(final Optional<UploadedPosition> localProgress) {
      final long nextIndexToUpload =
          localProgress
              .map(local -> local.index() + 1L)
              .orElse(Math.max(journalFirstIndex, initialStart.uploadStartIndex()));
      final OptionalLong lastUploadedPosition =
          localProgress.map(UploadedPosition::position).orElse(OptionalLong.empty());
      record(nextIndexToUpload, lastUploadedPosition);
    }

    private void record(final long nextIndexToUpload, final OptionalLong lastUploadedPosition) {
      reader.seek(nextIndexToUpload);
      final long lagBytes = reader.bytesUntilIndex(targetIndex);
      final OptionalLong oldestPendingTimestamp =
          lagBytes > 0L
              ? peekOldestPendingRecordTimestamp(nextIndexToUpload)
              : OptionalLong.empty();
      final long heldBytes = computeHeldBytes(nextIndexToUpload, lagBytes, lastUploadedPosition);
      metrics.recordLag(lagBytes, heldBytes, oldestPendingTimestamp);
    }

    private long computeHeldBytes(
        final long nextIndexToUpload,
        final long lagBytes,
        final OptionalLong lastUploadedPosition) {
      if (lastUploadedPosition.isPresent()) {
        final long position = lastUploadedPosition.getAsLong();
        try {
          // Compaction can reclaim up through the entry covering the uploaded position; entries
          // after it remain held by upload retention (0 when caught up on an application entry,
          // or trailing recordless entries when the latest uploaded entry carried no records).
          final long retentionBoundary =
              Math.min(nextIndexToUpload, firstIndexAfterCoveringEntry(position));
          if (retentionBoundary == nextIndexToUpload) {
            return lagBytes;
          }
          reader.seek(retentionBoundary);
          return Math.max(lagBytes, reader.bytesUntilIndex(targetIndex));
        } catch (final UnsupportedOperationException e) {
          return lagBytes;
        }
      }
      // Without an uploaded record position, compaction falls back to the initial backup checkpoint
      // boundary (or journal head when no prior backup exists).
      final long fallbackBoundary =
          Math.max(journalFirstIndex, initialStart.confirmedCheckpointIndex());
      if (fallbackBoundary >= nextIndexToUpload) {
        return lagBytes;
      }
      reader.seek(fallbackBoundary);
      return Math.max(lagBytes, reader.bytesUntilIndex(targetIndex));
    }

    /**
     * Returns the index after the retained entry covering {@code position}. If compaction already
     * removed that entry, {@link JournalReader#seekToAsqn(long)} falls back to the journal head,
     * which covers nothing (e.g. a recordless entry) and so stays held itself.
     */
    private long firstIndexAfterCoveringEntry(final long position) {
      final long seekIndex = reader.seekToAsqn(position);
      if (!reader.hasNext()) {
        return seekIndex;
      }
      final long asqn = reader.next().asqn();
      return asqn >= 0L && asqn <= position ? seekIndex + 1L : seekIndex;
    }

    private OptionalLong peekOldestPendingRecordTimestamp(final long fromIndex) {
      reader.seek(fromIndex);
      int scanned = 0;
      while (reader.hasNext()
          && reader.getNextIndex() <= targetIndex
          && scanned < MAX_LAG_TIMESTAMP_SCAN_ENTRIES) {
        final JournalRecord journalRecord = reader.next();
        scanned++;
        final RaftEntry entry = raftEntryReader.read(journalRecord.data());
        if (entry instanceof RaftEntry.Application) {
          final var rawRecord = entry.records().next();
          if (rawRecord != null && rawRecord.timestamp() > 0L) {
            return OptionalLong.of(rawRecord.timestamp());
          }
        }
      }
      return OptionalLong.empty();
    }
  }

  /**
   * Where a partition starts uploading when neither {@link UploadProgress} nor the object store
   * holds uploads of its history, and which confirmed backup checkpoint the log before it belongs
   * to. Starting before the checkpoint, e.g. after the latest local snapshot, also uploads the log
   * a restore needs on top of that snapshot.
   *
   * @param uploadStartIndex the first index to upload, or 0 to start at the journal head. If the
   *     journal no longer holds it, the entries in between are a gap unless the journal still holds
   *     the confirmed checkpoint entry.
   * @param confirmedCheckpointIndex the index of the latest confirmed backup's checkpoint entry, a
   *     pre-head index if compaction already removed it, or 0 if there is no confirmed backup. A
   *     retained checkpoint entry supersedes earlier compaction gaps.
   */
  public record InitialUploadStart(long uploadStartIndex, long confirmedCheckpointIndex) {

    /** No confirmed backup: uploads start at the journal head. */
    public static final InitialUploadStart FROM_HEAD = new InitialUploadStart(0L, 0L);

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

    /** Deferred because {@link HistorySupplier#current()} has no cluster identity yet. */
    enum Deferred implements UploadResult {
      INSTANCE
    }

    /** Already caught up through {@code lastUploadedIndex}; no object-store PUTs issued. */
    record UpToDate(long lastUploadedIndex) implements UploadResult {}

    /** Uploaded one or more {@code .seg} objects advancing progress to {@code position}. */
    record Uploaded(UploadedPosition position, int objectsWritten, long compressedBytes)
        implements UploadResult {}
  }

  /**
   * The journal no longer holds the next index to upload, e.g. because compaction moved its head
   * past it while uploading. The upload must resolve its start again instead of continuing from the
   * new head.
   */
  private static final class JournalHeadMovedException extends RuntimeException {
    private JournalHeadMovedException(final long expectedIndex, final long actualIndex) {
      super(
          "expected index %d but the journal continues at %d".formatted(expectedIndex, actualIndex),
          null,
          false,
          false);
    }
  }

  private record StartState(
      long resumeAfterIndex,
      OptionalLong lastPosition,
      Continuity continuity,
      boolean requiresHistoryReset) {}

  /** The latest uploaded segment found in the store. */
  private record StoreTail(
      String segmentKey, long index, OptionalLong position, Continuity continuity) {}

  /** The resolved continuity of {@code historyId}'s uploads. */
  private record KnownContinuity(UUID historyId, Continuity continuity) {}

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

      static NonContiguous decode(final byte[] marker, final long fallbackSinceIndex) {
        final long since = marker.length == Long.BYTES ? ByteBuffer.wrap(marker).getLong() : 0L;
        return new NonContiguous(since > 0L ? since : fallbackSinceIndex);
      }

      byte[] encode() {
        return ByteBuffer.allocate(Long.BYTES).putLong(sinceIndex).array();
      }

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

  private record ListedSegment(BackupSegmentKey key, StoredObject object) {}

  private record BufferedEntry(long index, UnsafeBuffer serializedRecord) {}

  private record ChunkResult(String key, BackupSegmentFooter footer, long compressedBytes) {}
}
