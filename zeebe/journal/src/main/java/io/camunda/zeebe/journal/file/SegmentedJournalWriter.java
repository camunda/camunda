/*
 * Copyright 2017-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.journal.file;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.journal.JournalException.SegmentFull;
import io.camunda.zeebe.journal.JournalException.SegmentSizeTooSmall;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.util.Collection;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class SegmentedJournalWriter {
  private static final Logger LOGGER = LoggerFactory.getLogger(SegmentedJournalWriter.class);
  private final SegmentsManager segments;
  private final JournalMetaStore metaStore;
  private final JournalMetrics journalMetrics;
  // Volatile, as it may be read and advanced by flushing threads other than the writing thread.
  // Flushes advance it while holding the journal's read lock, truncations lower it while holding
  // the write lock, so the two never interleave.
  private volatile long lastFlushedIndex;

  private Segment currentSegment;
  private SegmentWriter currentWriter;

  SegmentedJournalWriter(
      final SegmentsManager segments,
      final JournalMetaStore metaStore,
      final JournalMetrics journalMetrics) {
    this.segments = segments;
    this.metaStore = metaStore;
    this.journalMetrics = journalMetrics;

    lastFlushedIndex = metaStore.loadLastFlushedIndex();
    currentSegment = requireNonNull(segments.getLastSegment(), "journal not open");
    currentWriter = currentSegment.writer();
  }

  long getLastIndex() {
    return currentWriter.getLastIndex();
  }

  long getNextIndex() {
    return currentWriter.getNextIndex();
  }

  long getLastFlushedIndex() {
    return lastFlushedIndex;
  }

  JournalRecord append(final long asqn, final BufferWriter recordDataWriter) {
    return appendInCurrentSegmentOrNext(
        segmentWriter -> segmentWriter.append(asqn, recordDataWriter));
  }

  void append(final JournalRecord journalRecord) {
    appendInCurrentSegmentOrNext(segmentWriter -> segmentWriter.append(journalRecord));
  }

  JournalRecord append(final long checksum, final byte[] serializedRecord) {
    return appendInCurrentSegmentOrNext(
        segmentWriter -> segmentWriter.append(checksum, serializedRecord));
  }

  /**
   * Tries to append a record using the given inSegmentAppender. If the segment is full, a new
   * segment is created and tries to attempt the record in the new segment.
   *
   * @param inSegmentAppender A method that appends a record in a given segment, returns a journal
   *     record if successfully appended or returns SegmentFull.
   * @return the appended journal record
   */
  private JournalRecord appendInCurrentSegmentOrNext(
      final Function<SegmentWriter, Either<SegmentFull, JournalRecord>> inSegmentAppender) {
    final var appendResult = inSegmentAppender.apply(currentWriter);
    if (appendResult.isRight()) {
      return appendResult.get();
    }

    if (currentSegment.index() == currentWriter.getNextIndex()) {
      throw new SegmentSizeTooSmall("Failed appending, segment size is too small");
    }

    journalMetrics.observeSegmentCreation(this::createNewSegment);
    final var appendResultOnNewSegment = inSegmentAppender.apply(currentWriter);
    if (appendResultOnNewSegment.isLeft()) {
      throw appendResultOnNewSegment.getLeft();
    }
    return appendResultOnNewSegment.get();
  }

  void reset(final long index) {
    // reset the last flushed index before writing anything, so that a restart after a crash in the
    // middle of the reset treats every segment as not flushed: it then discards the new first
    // segment if it does not continue the old segments left, instead of refusing to open the
    // journal
    metaStore.resetLastFlushedIndex();
    try {
      segments.resetSegments(index);
      // the new segment is empty; the next flush stores this
      lastFlushedIndex = index - 1;
    } catch (final RuntimeException e) {
      // the old segments are left, or the oldest of them; the next flush must not store an index
      // after them. Until then, no index is stored: the reset was to delete these entries anyway
      final var lastSegment = requireNonNull(segments.getCurrentSegment(), "journal not open");
      lastFlushedIndex = Math.min(lastFlushedIndex, lastSegment.lastIndex());
      throw e;
    } finally {
      currentSegment = requireNonNull(segments.getCurrentSegment(), "journal not open");
      currentWriter = currentSegment.writer();
    }
  }

  /**
   * Deletes all records after the given index.
   *
   * @param index the index to delete after, inclusive
   * @param preserveDeletedRecords when true, the deleted records are left in place instead of being
   *     overwritten by the records appended next. Deleting records only unmaps a segment once the
   *     last reader let go of it, but the records deleted from the middle of a segment are unmapped
   *     by nobody: the next append simply writes over them. Callers that hand out records to be
   *     read straight from a segment have to preserve them, or a reader can end up reading memory
   *     that was overwritten while it was reading.
   */
  void deleteAfter(final long index, final boolean preserveDeletedRecords) {
    // lower the last flushed index first to avoid corruption on restart in case of partial
    // truncation (e.g. the node crashed while deleting segments); never raise it, otherwise
    // entries before the truncation index that were not flushed yet are skipped by later flushes
    if (index < lastFlushedIndex) {
      lastFlushedIndex = index;
      metaStore.storeLastFlushedIndex(index);
    }

    // Delete all segments with first indexes greater than the given index.
    while (index < currentSegment.index() && currentSegment != segments.getFirstSegment()) {
      segments.removeSegment(currentSegment);
      currentSegment = requireNonNull(segments.getLastSegment(), "journal not open");
      currentWriter = currentSegment.writer();
    }

    // Only records in the middle of a segment are overwritten by the next append; if the segment
    // already ends at the given index, everything after it was in the segments deleted above.
    final var overwritesDeletedRecords = index < currentWriter.getLastIndex();

    // Reset last entry position in descriptor to 0, to ensure that after a restart it is not using
    // the old truncated entry.
    currentSegment.resetLastEntryInDescriptor();
    // Truncate down to the current index, such that the last index is `index`, and the next index
    // `index + 1`
    currentWriter.truncate(index);
    if (overwritesDeletedRecords) {
      currentSegment.markTruncated(index);
    }

    if (overwritesDeletedRecords && preserveDeletedRecords) {
      LOGGER.debug(
          "Continuing in a new segment after deleting records after index {}, to keep the deleted records readable",
          index);
      if (currentWriter.getLastIndex() < currentSegment.index()) {
        // Nothing is left of this segment, so replacing it is enough: a deleted segment is only
        // unmapped once the last reader let go of it.
        currentSegment = segments.resetSegments(index + 1);
      } else {
        // flushes the truncation before the next segment exists, see #createNewSegment
        journalMetrics.observeSegmentCreation(this::createNewSegment);
      }
      currentWriter = currentSegment.writer();
    }
  }

  void flush() throws FlushException {
    // even if the next flush index has not been written, this will always flush at least the last
    // segment if only to cover cases such as truncating the log, where the next flush index may not
    // have been written yet but we still want to flush that segment after modifying it
    flush(segments.getTailSegments(lastFlushedIndex + 1).values());
  }

  /**
   * Fetches all segments with a last index greater than or equal to current {@link
   * #getLastFlushedIndex()}. These are then flushed in order. The {@link Segment#lastIndex()} of
   * the last successful segment to be flushed will be stored in the given {@link JournalMetaStore}.
   * This relies on the given segments not including segments created while flushing, see {@link
   * SegmentsManager#getTailSegments(long)}.
   *
   * @param dirtySegments the list of segments which need to be flushed
   */
  private void flush(final Collection<? extends FlushableSegment> dirtySegments)
      throws FlushException {
    final var segmentsCount = dirtySegments.size();
    long flushedIndex = -1;

    if (segmentsCount == 0) {
      LOGGER.debug(
          "No segments to flush for index {}; there may be nothing to flush", flushedIndex);
    }

    try {
      for (final var segment : dirtySegments) {
        final long lastSegmentIndex = segment.lastIndex();
        segment.flush(); // throws FlushException
        flushedIndex = lastSegmentIndex;
      }
    } finally {
      advanceLastFlushedIndex(flushedIndex, segmentsCount);
    }
  }

  /**
   * Stores whatever we managed to flush to avoid doing it again. Concurrent flushes may race here,
   * so the index is only ever advanced, and stored together with the in-memory index. As this is
   * called while holding the journal's read lock, it cannot overtake a truncation, which lowers the
   * index while holding the write lock. The index is stored before it is published in memory: if
   * storing fails, the next flush stores it again, instead of skipping it as already flushed.
   */
  private synchronized void advanceLastFlushedIndex(
      final long flushedIndex, final int segmentsCount) {
    if (flushedIndex > lastFlushedIndex) {
      // only checked when assertions are enabled, i.e. in tests
      assert segments.firstSegmentNotForcedUpTo(flushedIndex) == null
          : "Expected all records up to index %d to be forced, but segment %s was not"
              .formatted(flushedIndex, segments.firstSegmentNotForcedUpTo(flushedIndex));
      LOGGER.trace(
          "Flushed {} segment(s), from index {} to index {}",
          segmentsCount,
          lastFlushedIndex,
          flushedIndex);
      metaStore.storeLastFlushedIndex(flushedIndex);
      lastFlushedIndex = flushedIndex;
    }
  }

  private void createNewSegment() {
    currentSegment.updateDescriptor();

    // Recovery finds the end of a segment's records by the invalidated frame that truncating left
    // behind. Flush a truncated segment before the next segment exists, or a restart can find the
    // deleted records after it, and discard the next segment as overlapping, although its records
    // may be acknowledged. Flushes do not cover it otherwise: they start from the segment after the
    // flushed index, which is the next segment once its records are appended.
    if (currentSegment.hasUnforcedTruncation()) {
      try {
        currentSegment.flush();
      } catch (final FlushException e) {
        throw new JournalException("Failed to flush truncated segment before rolling over", e);
      }
    }

    currentSegment = segments.getNextSegment();
    currentWriter = currentSegment.writer();
  }
}
