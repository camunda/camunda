/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.journal.JournalException.InvalidIndex;
import io.camunda.zeebe.journal.JournalException.OutOfDiskSpace;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Queue;
import java.util.SortedMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Create new segments. Load existing segments from the disk. Keep track of all segments. */
final class SegmentsManager implements AutoCloseable {

  private static final long FIRST_SEGMENT_ID = 1;
  private static final long INITIAL_INDEX = 1;
  private static final long INITIAL_ASQN = SegmentedJournal.ASQN_IGNORE;

  private static final Logger LOG = LoggerFactory.getLogger(SegmentsManager.class);

  private final NavigableMap<Long, Segment> segments = new ConcurrentSkipListMap<>();
  private final ThrottledLogger throttledLog = new ThrottledLogger(LOG, Duration.ofSeconds(5));
  private @Nullable CompletableFuture<UninitializedSegment> nextSegment = null;
  // the deletion stops at the first failed segment and retries it later, so that the log on disk
  // never has a gap
  private final Queue<Segment> segmentsToDelete = new ConcurrentLinkedQueue<>();
  private CompletableFuture<Void> pendingDeletion = CompletableFuture.completedFuture(null);

  private final JournalMetrics journalMetrics;
  private final JournalIndex journalIndex;
  private final int maxSegmentSize;
  private final Path directory;
  private final SegmentLoader segmentLoader;
  private final String name;
  private final JournalMetaStore metaStore;
  private final Executor deletionExecutor;
  private final Supplier<ExecutorService> preparationExecutors;
  private @Nullable ExecutorService bgIoExecutor;

  private volatile @Nullable Segment currentSegment;

  SegmentsManager(
      final JournalIndex journalIndex,
      final int maxSegmentSize,
      final Path directory,
      final String name,
      final SegmentLoader segmentLoader,
      final JournalMetrics journalMetrics,
      final JournalMetaStore metaStore,
      final Executor deletionExecutor,
      final Supplier<ExecutorService> preparationExecutors) {
    this.name = checkNotNull(name, "name cannot be null");
    this.journalIndex = journalIndex;
    this.maxSegmentSize = maxSegmentSize;
    this.directory = directory;
    this.segmentLoader = segmentLoader;
    this.journalMetrics = journalMetrics;
    this.metaStore = metaStore;
    this.deletionExecutor = deletionExecutor;
    this.preparationExecutors = preparationExecutors;
  }

  @Override
  public void close() {
    try {
      deleteQueuedSegmentsNow();
    } catch (final RuntimeException e) {
      LOG.warn("{} - Failed to delete compacted segments on close", name, e);
      // the files stay on disk, and the next start loads them again
      segmentsToDelete.forEach(
          segment -> {
            segment.close();
            journalMetrics.decPendingSegmentDeletions();
          });
      segmentsToDelete.clear();
    }
    segments
        .values()
        .forEach(
            segment -> {
              LOG.debug("Closing segment: {}", segment);
              segment.close();
            });

    if (nextSegment != null) {
      try {
        nextSegment.join();
      } catch (final Exception e) {
        LOG.warn(
            "Next segment preparation failed during close, ignoring and proceeding to close", e);
      }
      nextSegment = null;
    }

    CloseHelper.close(
        e ->
            LOG.warn(
                "Failed to close the background I/O executor of journal {}; its thread may leak",
                name,
                e),
        bgIoExecutor);
    bgIoExecutor = null;
    currentSegment = null;
  }

  @Nullable Segment getCurrentSegment() {
    return currentSegment;
  }

  @Nullable Segment getFirstSegment() {
    final Map.Entry<Long, Segment> segment = segments.firstEntry();
    return segment != null ? segment.getValue() : null;
  }

  @Nullable Segment getLastSegment() {
    final Map.Entry<Long, Segment> segment = segments.lastEntry();
    return segment != null ? segment.getValue() : null;
  }

  /**
   * Creates and returns the next segment.
   *
   * @return The next segment.
   * @throws IllegalStateException if the segment manager is not open
   */
  Segment getNextSegment() {
    final var lastSegment = getLastSegment();
    final var lastWrittenAsqn = lastSegment != null ? lastSegment.lastAsqn() : INITIAL_ASQN;
    final var nextSegmentIndex =
        requireNonNull(currentSegment, "currentSegment is null").lastIndex() + 1;
    final var segment = takeNextSegment(nextSegmentIndex, lastWrittenAsqn);

    // Add the segment before it becomes the current one: a concurrent flush which finds the current
    // segment must also find it in the segments, see #getTailSegments(long)
    segments.put(nextSegmentIndex, segment);
    currentSegment = segment;
    prepareNextSegment();
    journalMetrics.incSegmentCount();
    return segment;
  }

  /**
   * Takes the pre-created segment and lets it start at the given index. Creates a new segment
   * instead if none was pre-created, or if pre-creating it failed.
   */
  private Segment takeNextSegment(final long index, final long lastWrittenAsqn) {
    final var preparedSegment = nextSegment;
    nextSegment = null;
    if (preparedSegment != null) {
      try {
        return preparedSegment.join().initializeForUse(index, lastWrittenAsqn, journalMetrics);
      } catch (final CompletionException e) {
        LOG.error("Failed to acquire next segment, retrying synchronously now.", e);
      }
    }

    final var lastSegment = getLastSegment();
    final var descriptor =
        SegmentDescriptor.builder()
            .withId(lastSegment != null ? lastSegment.descriptor().id() + 1 : FIRST_SEGMENT_ID)
            .withIndex(index)
            .withMaxSegmentSize(maxSegmentSize)
            .build();
    return createSegment(descriptor, lastWrittenAsqn);
  }

  @Nullable Segment getNextSegment(final long index) {
    final Map.Entry<Long, Segment> nextSegment = segments.higherEntry(index);
    return nextSegment != null ? nextSegment.getValue() : null;
  }

  @Nullable Segment getSegment(final long index) {
    // Check if the current segment contains the given index first in order to prevent an
    // unnecessary map lookup. Read it once, as it may change concurrently: checking one segment and
    // returning the next would skip the records before its first index, e.g. when flushing.
    final var current = currentSegment;
    if (current != null && index > current.index()) {
      return current;
    }

    // If the index is in another segment, get the entry with the next lowest first index.
    final Map.Entry<Long, Segment> segment = segments.floorEntry(index);
    if (segment != null) {
      return segment.getValue();
    }
    return getFirstSegment();
  }

  private long getFirstIndex() {
    final var firstSegment = getFirstSegment();
    return firstSegment != null ? firstSegment.index() : 0;
  }

  boolean deleteUntil(final long index) {
    final Map.Entry<Long, Segment> segmentEntry = segments.floorEntry(index);
    if (segmentEntry == null) {
      scheduleQueuedDeletion();
      return false;
    }

    final SortedMap<Long, Segment> compactSegments =
        segments.headMap(segmentEntry.getValue().index());
    if (compactSegments.isEmpty()) {
      throttledLog.debug(
          "No segments can be deleted with index < {} (first log index: {})",
          index,
          getFirstIndex());
      // a previous deletion can have failed, and no new segment may become compactable soon
      scheduleQueuedDeletion();
      return false;
    }

    LOG.debug(
        "{} - Deleting log up from {} up to {} (removing {} segments)",
        name,
        getFirstIndex(),
        requireNonNull(compactSegments.get(compactSegments.lastKey())).index(),
        compactSegments.size());
    for (final Segment segment : compactSegments.values()) {
      segment.markAsClosed();
      // a running deletion can take the segment at once and must not decrement an uncounted segment
      journalMetrics.incPendingSegmentDeletions();
      segmentsToDelete.add(segment);
      journalMetrics.decSegmentCount();
    }
    // removes them from the segment map
    compactSegments.clear();

    journalIndex.deleteUntil(index);

    scheduleQueuedDeletion();

    return true;
  }

  private void scheduleQueuedDeletion() {
    if (!segmentsToDelete.isEmpty()) {
      // file deletion is slow, and appends and readers wait for the journal lock
      pendingDeletion =
          pendingDeletion
              .thenRunAsync(this::deleteQueuedSegments, deletionExecutor)
              // a failed stage must not skip the later stages
              .exceptionally(this::onDeletionFailed);
    }
  }

  private @Nullable Void onDeletionFailed(final Throwable error) {
    LOG.error(
        "{} - Failed to delete segment {}. The next compaction tries again.",
        name,
        segmentsToDelete.peek(),
        error);
    return null;
  }

  private void deleteQueuedSegments() {
    Segment segment;
    while ((segment = segmentsToDelete.peek()) != null) {
      LOG.trace("{} - Deleting segment: {}", name, segment);
      journalMetrics.observeSegmentDeletion(segment::delete);
      segmentsToDelete.remove();
      journalMetrics.decPendingSegmentDeletions();
    }
  }

  private void deleteQueuedSegmentsNow() {
    pendingDeletion.join();
    deleteQueuedSegments();
  }

  /**
   * Resets and returns the first segment in the journal.
   *
   * <p>The new first segment exists before any old segment is deleted. If creating it fails, e.g.
   * because the disk is full, the journal stays as it was. If deleting an old segment fails, the
   * older segments are kept, as a crash at that point would keep them, and the last of them is the
   * current segment again.
   *
   * <p>The caller must reset the last flushed index first, so that a restart after a crash in the
   * middle of the reset discards the new segment if it does not continue the old segments left.
   *
   * @param index the starting index of the journal
   * @return the first segment
   */
  Segment resetSegments(final long index) {
    // compacted segments that wait for deletion must not survive the reset: a restart would find
    // them before the new first segment
    deleteQueuedSegmentsNow();

    // the pre-created segment already holds the space the new segment needs; either way, the new
    // segment's ID is higher than the old ones, so that a restart reads it after them
    final var firstSegment = takeNextSegment(index, INITIAL_ASQN);
    try {
      // once the old segments are gone, the reset must survive a power loss
      firstSegment.flushDescriptor();
      deleteAllSegments();
    } catch (final RuntimeException e) {
      if (segments.isEmpty()) {
        // every old segment is gone, only finishing the deletion of the last one failed: the
        // journal is reset
        useFirstSegment(firstSegment, index);
      } else {
        discardSegment(firstSegment, e);
        currentSegment = getLastSegment();
      }
      throw e;
    }

    useFirstSegment(firstSegment, index);
    return firstSegment;
  }

  private void useFirstSegment(final Segment firstSegment, final long index) {
    currentSegment = firstSegment;
    segments.put(index, firstSegment);
    journalMetrics.incSegmentCount();
    // the reset took the pre-created segment, so the next roll-over needs a new one
    prepareNextSegment();
  }

  /**
   * Deletes the segments in reverse order, such that if the operation is interrupted (e.g. crash)
   * in the middle, there are no gaps in the log (or between the log and snapshot).
   */
  private void deleteAllSegments() {
    final Iterator<Segment> it = segments.descendingMap().values().iterator();
    while (it.hasNext()) {
      // we explicitly do not want to close the segment, as we may be only soft deleting it here to
      // allow readers to finish what they're doing and avoid a race condition with unmapping the
      // underlying buffer
      //noinspection resource
      final var segment = it.next();
      try {
        segment.delete();
      } finally {
        // a segment renamed for deletion is gone, even if the deletion failed after the rename
        if (segment.isMarkedForDeletion()) {
          it.remove();
          journalMetrics.decSegmentCount();
        }
      }
    }
  }

  /** Deletes the first segment of a reset that failed. */
  private void discardSegment(final Segment segment, final RuntimeException resetError) {
    try {
      segment.delete();
    } catch (final RuntimeException e) {
      // left on disk, a restart discards it, as nothing after the segments that are left is
      // flushed, or reads it as an empty segment right after them
      resetError.addSuppressed(e);
      segment.close();
    }
  }

  /**
   * Removes a segment.
   *
   * @param segment The segment to remove.
   */
  void removeSegment(final Segment segment) {
    //noinspection resource
    segments.remove(segment.index());
    journalMetrics.decSegmentCount();
    segment.delete();
    resetCurrentSegment();
  }

  /** Resets the current segment, creating a new segment if necessary. */
  private void resetCurrentSegment() {
    final Segment lastSegment = getLastSegment();
    if (lastSegment != null) {
      currentSegment = lastSegment;
    } else {
      final SegmentDescriptor descriptor =
          SegmentDescriptor.builder()
              .withId(FIRST_SEGMENT_ID)
              .withIndex(INITIAL_INDEX)
              .withMaxSegmentSize(maxSegmentSize)
              .build();

      currentSegment = createSegment(descriptor, INITIAL_ASQN);

      segments.put(1L, currentSegment);
      journalMetrics.incSegmentCount();
    }
  }

  /** Loads existing segments from the disk */
  void open() {
    final var openDurationTimer = journalMetrics.startJournalOpenDurationTimer();
    // Load existing log segments from disk.
    final var loadedSegments = loadSegments();
    for (int i = 0; i < loadedSegments.size(); i++) {
      final var segment = loadedSegments.get(i);
      final var next = i + 1 < loadedSegments.size() ? loadedSegments.get(i + 1) : null;
      if (next != null && next.index() == segment.index()) {
        // an empty segment, followed by the segment that a failed reset to its index left on disk;
        // a reset only deletes the segments it knows, so a crash after it would bring this one back
        deleteReplacedSegment(segment);
        continue;
      }
      segments.put(segment.descriptor().index(), segment);
      journalMetrics.incSegmentCount();
    }

    // If a segment doesn't already exist, create an initial segment starting at index 1.
    if (!segments.isEmpty()) {
      currentSegment = segments.lastEntry().getValue();
    } else {
      final SegmentDescriptor descriptor =
          SegmentDescriptor.builder()
              .withId(FIRST_SEGMENT_ID)
              .withIndex(INITIAL_INDEX)
              .withMaxSegmentSize(maxSegmentSize)
              .build();

      currentSegment = createSegment(descriptor, INITIAL_ASQN);

      segments.put(1L, currentSegment);
      journalMetrics.incSegmentCount();
    }
    // observe the journal open duration
    openDurationTimer.close();

    // Delete files that were previously marked for deletion but did not get deleted because the
    // node was stopped. It is safe to delete it now since there are no readers opened for these
    // segments.
    deleteDeferredFiles();

    // created last, so that nothing above can fail while holding an executor that no one would
    // close; the executor is only needed once open() has returned, to prepare the next segment
    bgIoExecutor = preparationExecutors.get();
  }

  private static void deleteReplacedSegment(final Segment segment) {
    try {
      segment.delete();
    } catch (final JournalException e) {
      if (!segment.isMarkedForDeletion()) {
        throw e;
      }
      // the next successful directory flush, at the latest the one of a reset, persists the rename
      LOG.warn("Failed to flush the deletion of the replaced segment {}", segment, e);
    }
  }

  /**
   * The executor that pre-creates the next segment of a journal: a single daemon thread, named
   * after the journal so that it can be found in thread dumps.
   */
  static ExecutorService newBackgroundIoExecutor(final String journalName) {
    return Executors.newSingleThreadExecutor(
        task ->
            Thread.ofPlatform().name("journal-bg-io-" + journalName).daemon(true).unstarted(task));
  }

  private void prepareNextSegment() {
    final var descriptor =
        SegmentDescriptor.builder()
            .withId(requireNonNull(currentSegment, "current segment is null").id() + 1)
            .withIndex(INITIAL_INDEX)
            .withMaxSegmentSize(maxSegmentSize)
            .build();
    nextSegment =
        CompletableFuture.supplyAsync(() -> createUninitializedSegment(descriptor), bgIoExecutor);
  }

  /**
   * Returns the segments from the one containing the given index up to the last segment at the time
   * of the call. Segments created afterwards are not included, even while the returned map is
   * iterated. A flush relies on this: a segment created while flushing may hold records which were
   * appended after the flush already flushed the previous segment.
   */
  SortedMap<Long, Segment> getTailSegments(final long index) {
    // First look for a segment that contains the index
    final var segment = getSegment(index);
    if (segment == null) {
      return Collections.emptySortedMap();
    }
    // Then use its first index to get the tail map. We can't get the tail map directly using the
    // given index, because it may be in the middle of a segment.
    return Collections.unmodifiableSortedMap(
        segments.subMap(segment.index(), true, segments.lastKey(), true)); // inclusive
  }

  private UninitializedSegment createUninitializedSegment(final SegmentDescriptor descriptor) {
    final var segmentFile = SegmentFile.createSegmentFile(name, directory, descriptor.id());
    return segmentLoader.createUninitializedSegment(segmentFile, descriptor, journalIndex);
  }

  private Segment createSegment(final SegmentDescriptor descriptor, final long lastWrittenAsqn) {
    try {
      return createSegmentFile(descriptor, lastWrittenAsqn);
    } catch (final OutOfDiskSpace e) {
      // callers compact on out of disk space and retry at once, before the deletion frees space
      try {
        deleteQueuedSegmentsNow();
      } catch (final RuntimeException deletionError) {
        // callers handle out of disk space in a special way, so the type must not change
        e.addSuppressed(deletionError);
        throw e;
      }
      return createSegmentFile(descriptor, lastWrittenAsqn);
    }
  }

  private Segment createSegmentFile(
      final SegmentDescriptor descriptor, final long lastWrittenAsqn) {
    final var segmentFile = SegmentFile.createSegmentFile(name, directory, descriptor.id());
    return segmentLoader.createSegment(segmentFile, descriptor, lastWrittenAsqn, journalIndex);
  }

  /**
   * Loads all segments from disk.
   *
   * @return A collection of segments for the log.
   */
  private List<Segment> loadSegments() {
    final var lastFlushedIndex = metaStore.loadLastFlushedIndex();

    // Ensure log directories are created.
    try {
      Files.createDirectories(directory);
    } catch (final IOException e) {
      throw new JournalException(
          String.format("Failed to create journal directory '%s'", directory), e);
    }

    final List<Segment> segments = new ArrayList<>();

    final List<Path> files = getSortedLogSegments();
    Segment previousSegment = null;
    for (int i = 0; i < files.size(); i++) {
      final Path file = files.get(i);
      Segment segment = null;

      try {
        LOG.debug("Found segment file: {}", file.getFileName());
        segment = loadExistingSegment(file, previousSegment);

        if (i > 0) {
          // throws CorruptedJournalException if there is gap
          checkForIndexGaps(segments.get(i - 1), segment);
        }

        final boolean isLastSegment = i == files.size() - 1;
        if (isLastSegment && segment.lastIndex() < lastFlushedIndex) {
          throw new CorruptedJournalException(
              "Expected to find records until index %d, but last index is %d"
                  .formatted(lastFlushedIndex, segment.lastIndex()));
        }

        verifyRolledSegment(segment, lastFlushedIndex);

        segments.add(segment);
        previousSegment = segment;
      } catch (final CorruptedJournalException e) {
        CloseHelper.quietClose(segment);
        final CorruptedJournalException failure;
        try {
          if (handleSegmentCorruption(files, segments, i, lastFlushedIndex)) {
            return segments;
          }
          failure =
              missingFlushedRecords(file, i == files.size() - 1, segments, lastFlushedIndex, e);
        } catch (final RuntimeException recoveryFailure) {
          recoveryFailure.addSuppressed(e);
          segments.forEach(Segment::close);
          throw recoveryFailure;
        }

        segments.forEach(Segment::close);
        throw failure;
      } catch (final RuntimeException e) {
        CloseHelper.quietClose(segment);
        segments.forEach(Segment::close);
        throw e;
      }
    }

    return segments;
  }

  /**
   * A record whose frame is valid but carries the wrong index is left over from before a
   * truncation. Loading a segment reports it as such, which is corruption like any other record
   * that cannot be read.
   */
  private Segment loadExistingSegment(final Path file, final @Nullable Segment previousSegment) {
    try {
      return segmentLoader.loadExistingSegment(
          file, previousSegment != null ? previousSegment.lastAsqn() : INITIAL_ASQN, journalIndex);
    } catch (final InvalidIndex e) {
      throw new CorruptedJournalException(
          "Failed to load the segment %s: %s".formatted(file, e.getMessage()), e);
    }
  }

  /**
   * Returns what to fail with when a file fails to load although flushed records are expected in
   * it. When the file is the unwritten one pre-created for the next roll, those records are missing
   * from the segment before it, which is then what to report; otherwise the load failure itself.
   */
  private CorruptedJournalException missingFlushedRecords(
      final Path failedFile,
      final boolean isLastFile,
      final List<Segment> loadedSegments,
      final long lastFlushedIndex,
      final CorruptedJournalException loadFailure) {
    // only the last file is pre-created, and only after a segment that was not rolled yet; the
    // records after a rolled segment can only be in the failed file
    if (!isLastFile
        || loadedSegments.isEmpty()
        || loadedSegments.getLast().descriptor().lastIndex() != 0
        || !isUnwritten(failedFile)) {
      return loadFailure;
    }

    try {
      verifySegmentRecords(loadedSegments.getLast(), lastFlushedIndex);
      return loadFailure;
    } catch (final CorruptedJournalException missingRecord) {
      missingRecord.addSuppressed(loadFailure);
      return missingRecord;
    }
  }

  /** A segment pre-created for the next roll has no descriptor yet, so its header is all zeros. */
  private static boolean isUnwritten(final Path segmentFile) {
    try (final var channel = FileChannel.open(segmentFile, StandardOpenOption.READ)) {
      final var header = ByteBuffer.allocate(SegmentDescriptorSerializer.currentEncodingLength());
      while (header.hasRemaining() && channel.read(header) > 0) {}
      for (int i = 0; i < header.position(); i++) {
        if (header.get(i) != 0) {
          return false;
        }
      }
      return true;
    } catch (final IOException e) {
      return false;
    }
  }

  /**
   * Fails if a record of the segment up to the required last index is missing. A zeroed record
   * looks like the end of the segment's records, so loading the segment cannot notice it.
   */
  private void verifySegmentRecords(final Segment segment, final long requiredLastIndex) {
    final var missingRecord = findMissingRecord(segment, requiredLastIndex);
    if (missingRecord != null) {
      throw missingRecord.failure();
    }
  }

  /**
   * Reads the records of a rolled segment up to the last index its descriptor names, as loading it
   * only reads that last record. A record that cannot be read was either flushed, which makes it
   * corruption, or lost in a crash before it was flushed. The segment then ends before it, and the
   * segments after it are deleted as they no longer follow it.
   */
  private void verifyRolledSegment(final Segment segment, final long lastFlushedIndex) {
    final var missingRecord = findMissingRecord(segment, segment.descriptor().lastIndex());
    if (missingRecord == null) {
      return;
    }

    // a segment that is lost from its first record on is deleted with the ones after it
    if (missingRecord.index() <= lastFlushedIndex || missingRecord.index() == segment.index()) {
      throw missingRecord.failure();
    }

    LOG.debug(
        "Found an unreadable record at index {} after the last flushed index {}; truncating the segment {} before it",
        missingRecord.index(),
        lastFlushedIndex,
        segment.file().file(),
        missingRecord.failure());
    segment.resetLastEntryInDescriptor();
    segment.writer().truncate(missingRecord.index() - 1);
  }

  private @Nullable MissingRecord findMissingRecord(
      final Segment segment, final long requiredLastIndex) {
    if (requiredLastIndex < segment.index()) {
      return null;
    }

    final var reader = segment.createReader();
    try {
      long index = segment.index();
      while (index <= requiredLastIndex) {
        if (!reader.hasNext()) {
          return new MissingRecord(
              index,
              new CorruptedJournalException(
                  ("Expected to read the record at index %d, but the segment %s ends before it;"
                          + " the journal is likely corrupted")
                      .formatted(index, segment.file().file())));
        }
        try {
          reader.next();
        } catch (final CorruptedJournalException | InvalidIndex e) {
          return new MissingRecord(
              index,
              new CorruptedJournalException(
                  "Failed to read the record at index %d of the segment %s: %s"
                      .formatted(index, segment.file().file(), e.getMessage()),
                  e));
        }
        index++;
      }
      return null;
    } finally {
      reader.close();
    }
  }

  private void checkForIndexGaps(final Segment prevSegment, final Segment segment) {
    if (prevSegment.lastIndex() != segment.index() - 1) {
      throw new CorruptedJournalException(
          String.format(
              "Log segment %s is not aligned with previous segment %s (last index: %d).",
              segment, prevSegment, prevSegment.lastIndex()));
    }
  }

  /** Returns true if segments after corrupted segment were deleted; false, otherwise */
  private boolean handleSegmentCorruption(
      final List<Path> files,
      final List<Segment> segments,
      final int failedIndex,
      final long lastFlushedIndex) {
    // if we've never flushed anything, then we can simply go head and delete the segment; otherwise
    // fail if we've already flushed the failing index
    if (metaStore.hasLastFlushedIndex()) {
      long lastSegmentIndex = 0;

      if (!segments.isEmpty()) {
        final Segment previousSegment = segments.get(segments.size() - 1);
        lastSegmentIndex = previousSegment.lastIndex();
      }

      if (lastFlushedIndex > lastSegmentIndex) {
        return false;
      }
    }

    deleteUnflushedSegments(files, failedIndex, lastFlushedIndex);
    return true;
  }

  private void deleteUnflushedSegments(
      final List<Path> files, final int failedIndex, final long lastFlushedIndex) {
    LOG.debug(
        "Found corrupted segment after last ack'ed index {}. Deleting segments {} - {}",
        lastFlushedIndex,
        files.get(failedIndex).getFileName(),
        files.get(files.size() - 1).getFileName());

    for (int i = failedIndex; i < files.size(); i++) {
      final Path file = files.get(i);
      try {
        Files.delete(file);
      } catch (final IOException e) {
        throw new JournalException(
            String.format(
                "Failed to delete log segment '%s' when handling corruption.", file.getFileName()),
            e);
      }
    }
  }

  /** Returns a list of valid log segments sorted by their id which may be empty but not null. */
  private List<Path> getSortedLogSegments() {
    if (!Files.isDirectory(directory)) {
      throw new IllegalStateException(
          String.format(
              "Could not list files in directory '%s'. Either the path doesn't point to a directory or an I/O error occurred.",
              directory));
    }

    try (final var stream = Files.list(directory)) {
      return stream
          .filter(p -> Files.isRegularFile(p) && SegmentFile.isSegmentFile(name, p))
          .sorted(
              Comparator.comparingInt(
                  p -> SegmentFile.getSegmentIdFromPath(p.getFileName().toString())))
          .toList();
    } catch (final IOException e) {
      throw new JournalException(
          String.format("Failed to list segment files in directory '%s'", directory), e);
    }
  }

  private void deleteDeferredFiles() {
    try (final DirectoryStream<Path> segmentsToDelete =
        Files.newDirectoryStream(
            directory,
            path -> SegmentFile.isDeletedSegmentFile(name, path.getFileName().toString()))) {
      segmentsToDelete.forEach(this::deleteDeferredFile);
    } catch (final IOException e) {
      LOG.warn(
          "Could not delete segment files marked for deletion in {}. This can result in unnecessary disk usage.",
          directory,
          e);
    }
  }

  private void deleteDeferredFile(final Path segmentFileToDelete) {
    try {
      Files.deleteIfExists(segmentFileToDelete);
    } catch (final IOException e) {
      LOG.warn(
          "Could not delete file {} which is marked for deletion. This can result in unnecessary disk usage.",
          segmentFileToDelete,
          e);
    }
  }

  private record MissingRecord(long index, CorruptedJournalException failure) {}
}
