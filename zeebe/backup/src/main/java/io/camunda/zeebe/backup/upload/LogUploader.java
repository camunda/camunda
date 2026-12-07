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
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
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
   * history that resumed across a log-compaction gap ({@link Options#allowGaps()}). Preserving this
   * marker lets store-tail recovery retain {@code contiguous = false} without scanning the entire
   * history.
   */
  static final int METADATA_KEY_NON_CONTIGUOUS = 0x7001;

  private static final Map<Integer, byte[]> NON_CONTIGUOUS_METADATA =
      Map.of(METADATA_KEY_NON_CONTIGUOUS, new byte[] {1});

  /**
   * Fixed entry header written by {@link BackupSegmentWriter} before each serialized {@code
   * RecordData} inside a zstd frame. Used so each frame batch reaches {@code maxFrameBytes} on the
   * exact same entry as {@link BackupSegmentWriter}, guaranteeing no active zstd frame stays open
   * after a {@link BackupCompressor#compress} call returns.
   */
  private static final int ENTRY_FRAME_OVERHEAD_BYTES = BackupSegmentWriter.ENTRY_HEADER_LENGTH;

  private static final int LIST_PAGE_SIZE = 1000;
  private static final int MAX_LAG_TIMESTAMP_SCAN_ENTRIES = 64;
  private static final Logger LOG = LoggerFactory.getLogger(LogUploader.class);

  private final int partitionId;
  private final ObjectStore objectStore;
  private final Supplier<JournalReader> readerSupplier;
  private final UploadProgress uploadProgress;
  private final Consumer<UploadedPosition> progressListener;
  private final HistorySupplier historySupplier;
  private final LongSupplier initialStartIndexSupplier;
  private final BackupCompressor compressor;
  private final Path scratchDirectory;
  private final LogUploadMetrics metrics;
  private final Options options;
  private final int listPageSize;

  private final Object uploadLock = new Object();
  private @Nullable UUID manifestVerifiedForHistory;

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
        initialStartIndexSupplier,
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
      final LongSupplier initialStartIndexSupplier,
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
    this.initialStartIndexSupplier =
        Objects.requireNonNull(initialStartIndexSupplier, "initialStartIndexSupplier");
    this.compressor = Objects.requireNonNull(compressor, "compressor");
    this.scratchDirectory = Objects.requireNonNull(scratchDirectory, "scratchDirectory");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.options = Objects.requireNonNull(options, "options");
    this.listPageSize = listPageSize;
  }

  /**
   * Uploads committed journal entries up to {@code targetIndex} (inclusive), cutting {@code .seg}
   * objects at {@link Options#maxObjectBytes()} raw bytes and advancing {@link UploadProgress}
   * after each uploaded object.
   *
   * <p>Serialized per partition via an internal lock so periodic ticks and on-demand backup catchup
   * never race.
   */
  public UploadResult uploadUpTo(final long targetIndex) {
    if (targetIndex < 0L) {
      throw new IllegalArgumentException("Expected non-negative targetIndex, got " + targetIndex);
    }
    synchronized (uploadLock) {
      return uploadUpToLocked(targetIndex);
    }
  }

  private UploadResult uploadUpToLocked(final long targetIndex) {
    final var historyOpt = historySupplier.current();
    if (historyOpt.isEmpty()) {
      updateDeferredMetrics();
      return UploadResult.Deferred.INSTANCE;
    }
    final HistoryInfo history = historyOpt.get();
    final var logId = new LogId(history.clusterId(), history.tenantId(), partitionId);
    final var historyId = history.historyId();

    try (final JournalReader reader = readerSupplier.get()) {
      final var raftEntryReader = new RaftEntryReader();
      final long journalFirstIndex = reader.seekToFirst();
      final boolean journalHasEntries = reader.hasNext();
      final long initialStartIndex = initialStartIndexSupplier.getAsLong();

      // Publish lag and upload-held bytes from local progress before performing any store I/O so
      // an initial outage immediately reflects the committed backlog and its true record age.
      recordLagFromLocalProgress(
          reader, historyId.toString(), journalFirstIndex, initialStartIndex, raftEntryReader);

      if (!journalHasEntries
          && journalFirstIndex <= 1L
          && uploadProgress.current().isEmpty()
          && initialStartIndex <= 1L) {
        return new UploadResult.UpToDate(0L);
      }

      final StartState start =
          resolveStartState(logId, historyId, journalFirstIndex, initialStartIndex);
      final long nextIndexToUpload = start.resumeAfterIndex() + 1L;
      if (!journalHasEntries || nextIndexToUpload > targetIndex) {
        recordLagAndHeldMetrics(
            reader,
            nextIndexToUpload,
            start.lastPosition(),
            journalFirstIndex,
            initialStartIndex,
            raftEntryReader);
        return new UploadResult.UpToDate(start.resumeAfterIndex());
      }

      reader.seek(nextIndexToUpload);
      if (!reader.hasNext() || reader.getNextIndex() > targetIndex) {
        recordLagAndHeldMetrics(
            reader,
            nextIndexToUpload,
            start.lastPosition(),
            journalFirstIndex,
            initialStartIndex,
            raftEntryReader);
        return new UploadResult.UpToDate(start.resumeAfterIndex());
      }

      // Refine lag and held metrics after resolving start state (e.g. after store recovery).
      recordLagAndHeldMetrics(
          reader,
          nextIndexToUpload,
          start.lastPosition(),
          journalFirstIndex,
          initialStartIndex,
          raftEntryReader);
      reader.seek(nextIndexToUpload);

      ensureHistoryManifest(logId, history);

      long lastUploadedIndex = start.resumeAfterIndex();
      OptionalLong lastPosition = start.lastPosition();
      final boolean contiguous = start.contiguous();
      boolean resetProgress = start.requiresHistoryReset();
      int objectsWritten = 0;
      long totalCompressedBytes = 0L;
      UploadedPosition latestUploaded = null;

      while (reader.hasNext() && reader.getNextIndex() <= targetIndex) {
        final ChunkResult chunk =
            stageAndUploadChunk(reader, targetIndex, logId, historyId, contiguous, raftEntryReader);
        final BackupSegmentFooter footer = chunk.footer();

        lastUploadedIndex = footer.indices().last();
        if (footer.positions().isPresent()) {
          lastPosition = OptionalLong.of(footer.positions().get().last());
        }
        final var updated =
            new UploadedPosition(historyId.toString(), lastUploadedIndex, lastPosition, contiguous);
        if (resetProgress) {
          uploadProgress.reset(updated);
          resetProgress = false;
        } else {
          uploadProgress.advance(updated);
        }
        progressListener.accept(updated);
        latestUploaded = updated;

        objectsWritten++;
        totalCompressedBytes += chunk.compressedBytes();
        metrics.recordUploaded(chunk.compressedBytes(), footer.latestRecordTimestamp());
        recordLagAndHeldMetrics(
            reader,
            lastUploadedIndex + 1L,
            lastPosition,
            journalFirstIndex,
            initialStartIndex,
            raftEntryReader);
        reader.seek(lastUploadedIndex + 1L);
      }

      if (latestUploaded == null) {
        return new UploadResult.UpToDate(lastUploadedIndex);
      }
      return new UploadResult.Uploaded(latestUploaded, objectsWritten, totalCompressedBytes);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to upload backup log for partition " + partitionId, e);
    }
  }

  private void recordLagFromLocalProgress(
      final JournalReader reader,
      final String historyIdText,
      final long journalFirstIndex,
      final long initialStartIndex,
      final RaftEntryReader raftEntryReader) {
    final var localOpt = uploadProgress.current();
    if (localOpt.isPresent() && localOpt.get().historyId().equals(historyIdText)) {
      final var local = localOpt.get();
      recordLagAndHeldMetrics(
          reader,
          local.index() + 1L,
          local.position(),
          journalFirstIndex,
          initialStartIndex,
          raftEntryReader);
    } else {
      final long startBoundary = Math.max(journalFirstIndex, initialStartIndex);
      recordLagAndHeldMetrics(
          reader,
          startBoundary,
          OptionalLong.empty(),
          journalFirstIndex,
          initialStartIndex,
          raftEntryReader);
    }
  }

  private void recordLagAndHeldMetrics(
      final JournalReader reader,
      final long nextIndexToUpload,
      final OptionalLong lastUploadedPosition,
      final long journalFirstIndex,
      final long initialStartIndex,
      final RaftEntryReader raftEntryReader) {
    reader.seek(nextIndexToUpload);
    final long lagBytes = reader.bytesUntilEnd();
    final OptionalLong oldestPendingTimestamp =
        lagBytes > 0L
            ? peekOldestPendingRecordTimestamp(reader, nextIndexToUpload, raftEntryReader)
            : OptionalLong.empty();
    final long heldBytes =
        computeHeldBytes(
            reader,
            nextIndexToUpload,
            lagBytes,
            lastUploadedPosition,
            journalFirstIndex,
            initialStartIndex);
    metrics.recordLag(lagBytes, heldBytes, oldestPendingTimestamp);
  }

  private long computeHeldBytes(
      final JournalReader reader,
      final long nextIndexToUpload,
      final long lagBytes,
      final OptionalLong lastUploadedPosition,
      final long journalFirstIndex,
      final long initialStartIndex) {
    if (lastUploadedPosition.isPresent()) {
      final long position = lastUploadedPosition.getAsLong();
      try {
        final long posIndex = reader.seekToAsqn(position);
        // Compaction can reclaim up through posIndex; entries after posIndex remain held by upload
        // retention (0 when caught up on an application entry, or trailing recordless entries when
        // the latest uploaded entry carried no application records).
        final long retentionBoundary = Math.min(nextIndexToUpload, posIndex + 1L);
        if (retentionBoundary == nextIndexToUpload) {
          return lagBytes;
        }
        reader.seek(retentionBoundary);
        return Math.max(lagBytes, reader.bytesUntilEnd());
      } catch (final UnsupportedOperationException e) {
        return lagBytes;
      }
    }
    // Without an uploaded record position, compaction falls back to the initial backup checkpoint
    // boundary (or journal head when no prior backup exists).
    final long fallbackBoundary = Math.max(journalFirstIndex, initialStartIndex);
    if (fallbackBoundary >= nextIndexToUpload) {
      return lagBytes;
    }
    reader.seek(fallbackBoundary);
    return Math.max(lagBytes, reader.bytesUntilEnd());
  }

  private static OptionalLong peekOldestPendingRecordTimestamp(
      final JournalReader reader, final long fromIndex, final RaftEntryReader raftEntryReader) {
    reader.seek(fromIndex);
    int scanned = 0;
    while (reader.hasNext() && scanned < MAX_LAG_TIMESTAMP_SCAN_ENTRIES) {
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

  private void updateDeferredMetrics() {
    try (final JournalReader reader = readerSupplier.get()) {
      final var raftEntryReader = new RaftEntryReader();
      final long journalFirstIndex = reader.seekToFirst();
      final long initialStartIndex = initialStartIndexSupplier.getAsLong();
      final var current = uploadProgress.current();
      if (current.isPresent()) {
        recordLagAndHeldMetrics(
            reader,
            current.get().index() + 1L,
            current.get().position(),
            journalFirstIndex,
            initialStartIndex,
            raftEntryReader);
      } else {
        final long startBoundary = Math.max(journalFirstIndex, initialStartIndex);
        recordLagAndHeldMetrics(
            reader,
            startBoundary,
            OptionalLong.empty(),
            journalFirstIndex,
            initialStartIndex,
            raftEntryReader);
      }
    } catch (final RuntimeException e) {
      LOG.debug("Failed to refresh deferred upload lag metrics on partition {}", partitionId, e);
    }
  }

  private StartState resolveStartState(
      final LogId logId,
      final UUID historyId,
      final long journalFirstIndex,
      final long suggestedStart) {
    final String historyIdText = historyId.toString();
    final var localOpt = uploadProgress.current();

    if (localOpt.isPresent() && localOpt.get().historyId().equals(historyIdText)) {
      final var local = localOpt.get();
      if (local.index() >= journalFirstIndex - 1L) {
        return new StartState(local.index(), local.position(), local.contiguous(), false);
      }
      // Local progress lags behind journal compaction (e.g. Raft snapshot transfer while missing
      // UploadProgress broadcasts). Verify the object store before declaring a gap.
      return recoverFromStoreOrHandleGap(
          logId, historyId, journalFirstIndex, local.index(), !local.contiguous(), false);
    }

    final boolean switchingHistory = localOpt.isPresent();
    final var storeLatest = findLatestUploadedInStore(logId, historyId, false);
    if (storeLatest.isPresent()) {
      final var recovered = storeLatest.get();
      if (recovered.index() >= journalFirstIndex - 1L) {
        if (switchingHistory) {
          uploadProgress.reset(recovered);
        } else {
          uploadProgress.advance(recovered);
        }
        progressListener.accept(recovered);
        return new StartState(
            recovered.index(), recovered.position(), recovered.contiguous(), false);
      }
      // If uploads were previously disabled (clearing local progress) and a newer confirmed backup
      // checkpoint now exists at or past the compacted journal start, honor that newer checkpoint
      // as the restart boundary while preserving the discontinuity from the stale store tail.
      if (suggestedStart > recovered.index() + 1L && suggestedStart >= journalFirstIndex) {
        LOG.info(
            "Resuming log uploads on partition {} from newer confirmed backup checkpoint index {} (stale store tail was {}, journal starts at {}); marking range non-contiguous",
            partitionId,
            suggestedStart,
            recovered.index(),
            journalFirstIndex);
        return new StartState(suggestedStart - 1L, OptionalLong.empty(), false, switchingHistory);
      }
      return handleVerifiedGap(
          recovered.index() + 1L,
          journalFirstIndex,
          OptionalLong.of(recovered.index()),
          switchingHistory);
    }

    // No segments exist in this history yet; start at the last confirmed backup checkpoint index
    // (or journalFirstIndex when no prior backup exists). If the checkpoint index was already
    // compacted out of the journal, surface the gap instead of silently skipping it.
    if (suggestedStart > 0L && suggestedStart < journalFirstIndex) {
      return handleVerifiedGap(
          suggestedStart, journalFirstIndex, OptionalLong.empty(), switchingHistory);
    }
    final long startIndex = Math.max(journalFirstIndex, suggestedStart);
    return new StartState(startIndex - 1L, OptionalLong.empty(), true, switchingHistory);
  }

  private StartState recoverFromStoreOrHandleGap(
      final LogId logId,
      final UUID historyId,
      final long journalFirstIndex,
      final long localLastIndex,
      final boolean knownNonContiguous,
      final boolean switchingHistory) {
    final var storeLatest = findLatestUploadedInStore(logId, historyId, knownNonContiguous);
    if (storeLatest.isPresent()) {
      final var recovered = storeLatest.get();
      if (recovered.index() >= journalFirstIndex - 1L) {
        LOG.info(
            "Recovered upload progress from object store on partition {} (local index {} -> store index {})",
            partitionId,
            localLastIndex,
            recovered.index());
        if (switchingHistory) {
          uploadProgress.reset(recovered);
        } else {
          uploadProgress.advance(recovered);
        }
        progressListener.accept(recovered);
        return new StartState(
            recovered.index(), recovered.position(), recovered.contiguous(), false);
      }
      return handleVerifiedGap(
          recovered.index() + 1L,
          journalFirstIndex,
          OptionalLong.of(recovered.index()),
          switchingHistory);
    }
    return handleVerifiedGap(
        localLastIndex + 1L, journalFirstIndex, OptionalLong.empty(), switchingHistory);
  }

  private StartState handleVerifiedGap(
      final long expectedNextIndex,
      final long journalFirstIndex,
      final OptionalLong storeLastIndex,
      final boolean switchingHistory) {
    if (!options.allowGaps()) {
      throw new UploadGapException(expectedNextIndex, journalFirstIndex, storeLastIndex);
    }
    LOG.warn(
        "Detected log compaction gap on partition {} (expected next index {}, journal starts at {}, store tail {}); starting non-contiguous range",
        partitionId,
        expectedNextIndex,
        journalFirstIndex,
        storeLastIndex.isPresent() ? storeLastIndex.getAsLong() : "none");
    return new StartState(journalFirstIndex - 1L, OptionalLong.empty(), false, switchingHistory);
  }

  private Optional<UploadedPosition> findLatestUploadedInStore(
      final LogId logId, final UUID historyId, final boolean knownNonContiguous) {
    final String prefix = logId.segmentsPrefix(historyId);
    // Record only one pagination cursor per page (1000 objects) and retain only the current page's
    // matching descriptors so heap stays O(LIST_PAGE_SIZE) even for long-lived histories.
    final List<@Nullable String> pageStartAfters = new ArrayList<>();
    List<ListedSegment> currentPage = List.of();
    String startAfter = null;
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
        final ListedSegment candidate = pageSegments.get(i);
        if (tailSegment == null) {
          final var opened = openValidatedSegment(candidate, logId, historyId);
          if (opened.isPresent()) {
            tailSegment = opened.get();
            final var tailPositions = tailSegment.footer().positions();
            if (tailPositions.isPresent()) {
              latestPosition = OptionalLong.of(tailPositions.get().last());
              break;
            }
          }
        } else {
          final var footerOpt = readValidatedFooter(candidate, historyId);
          if (footerOpt.isPresent() && footerOpt.get().positions().isPresent()) {
            latestPosition = OptionalLong.of(footerOpt.get().positions().get().last());
            break;
          }
        }
      }
      if (tailSegment != null && latestPosition.isPresent()) {
        break;
      }
    }
    if (tailSegment == null) {
      return Optional.empty();
    }

    final BackupSegmentFooter tailFooter = tailSegment.footer();
    final long latestIndex = tailFooter.indices().last();
    final boolean contiguous =
        !knownNonContiguous
            && !tailSegment.metadata().unknown().containsKey(METADATA_KEY_NON_CONTIGUOUS);
    return Optional.of(
        new UploadedPosition(historyId.toString(), latestIndex, latestPosition, contiguous));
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

  private Optional<BackupSegmentFooter> readValidatedFooter(
      final ListedSegment segment, final UUID expectedHistoryId) {
    final StoredObject obj = segment.object();
    if (obj.size() < BackupSegmentFooter.LENGTH) {
      return Optional.empty();
    }
    final var tailOpt =
        objectStore.getRange(
            obj.key(), obj.size() - BackupSegmentFooter.LENGTH, BackupSegmentFooter.LENGTH);
    if (tailOpt.isEmpty() || tailOpt.get().length < BackupSegmentFooter.LENGTH) {
      return Optional.empty();
    }
    try {
      final var footer = BackupSegmentFooter.decode(tailOpt.get());
      if (!footer.historyId().equals(expectedHistoryId)
          || footer.indices().last() != segment.key().lastIndex()) {
        LOG.warn(
            "Ignoring segment '{}' with mismatched footer (history={}, lastIndex={})",
            obj.key(),
            footer.historyId(),
            footer.indices().last());
        return Optional.empty();
      }
      return Optional.of(footer);
    } catch (final BackupSegmentException e) {
      LOG.warn("Ignoring unreadable footer on segment '{}'", obj.key(), e);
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

  private ChunkResult stageAndUploadChunk(
      final JournalReader reader,
      final long targetIndex,
      final LogId logId,
      final UUID historyId,
      final boolean contiguous,
      final RaftEntryReader raftEntryReader)
      throws IOException {
    var writerOptions =
        BackupSegmentWriter.Options.DEFAULT
            .withLevel(BackupSegmentLevel.BROKER)
            .withMaxFrameBytes(options.maxFrameBytes());
    if (!contiguous) {
      writerOptions = writerOptions.withExtraMetadata(NON_CONTIGUOUS_METADATA);
    }

    try (final var staging = new StagingBuffer(scratchDirectory, options.spillThresholdBytes());
        final var writer = BackupSegmentWriter.open(staging, logId, historyId, writerOptions)) {
      final BackupSegmentFooter footer =
          writeChunkFrames(reader, targetIndex, writer, raftEntryReader);
      final String key = BackupSegmentKey.random(logId, historyId, footer.indices().last()).key();
      staging.uploadTo(objectStore, key);
      return new ChunkResult(footer, staging.size());
    }
  }

  private BackupSegmentFooter writeChunkFrames(
      final JournalReader reader,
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

    while (reader.hasNext() && reader.getNextIndex() <= targetIndex) {
      final JournalRecord record = reader.next();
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
          reader.seek(firstTrailingIndex);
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

  private record StartState(
      long resumeAfterIndex,
      OptionalLong lastPosition,
      boolean contiguous,
      boolean requiresHistoryReset) {}

  private record ListedSegment(BackupSegmentKey key, StoredObject object) {}

  private record BufferedEntry(long index, UnsafeBuffer serializedRecord) {}

  private record ChunkResult(BackupSegmentFooter footer, long compressedBytes) {}
}
