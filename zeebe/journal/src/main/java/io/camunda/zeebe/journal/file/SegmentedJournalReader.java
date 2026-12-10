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

import static io.camunda.zeebe.journal.file.SegmentedJournal.ASQN_IGNORE;

import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.record.RecordData;
import java.util.NoSuchElementException;
import java.util.function.IntConsumer;
import org.jspecify.annotations.Nullable;

class SegmentedJournalReader implements JournalReader {

  private static final long NO_TRUNCATION = Long.MIN_VALUE;

  private final SegmentedJournal journal;
  private Segment currentSegment;
  private SegmentReader currentReader;
  private final JournalMetrics metrics;
  private final boolean readsConcurrently;
  private int readPacerChunkBytes;
  private @Nullable IntConsumer readPacer;

  /**
   * The index a truncation deleted after, set by the truncating thread and applied by this reader's
   * own thread. Written while holding the journal's write lock and read while holding its read
   * lock, so the lock orders the two threads.
   */
  private long pendingTruncationIndex = NO_TRUNCATION;

  SegmentedJournalReader(
      final SegmentedJournal journal,
      final JournalMetrics journalMetrics,
      final boolean readsConcurrently) {
    this.journal = journal;
    metrics = journalMetrics;
    this.readsConcurrently = readsConcurrently;
    initialize();
  }

  /** Whether this reader is read by another thread than the one writing to the journal. */
  boolean readsConcurrently() {
    return readsConcurrently;
  }

  /** Initializes the reader to the given index. */
  private void initialize() {
    currentSegment = journal.getFirstSegment();
    currentReader = currentSegment.createReader();
  }

  @Override
  public boolean hasNext() {
    final var stamp = journal.acquireReadlock();
    try {
      return unsafeHasNext();
    } finally {
      journal.releaseReadlock(stamp);
    }
  }

  @Override
  public JournalRecord next() {
    final var pacer = readPacer;
    if (pacer != null) {
      paceNextRecord(pacer);
    }
    final var stamp = journal.acquireReadlock();
    try {
      return unsafeNext();
    } finally {
      journal.releaseReadlock(stamp);
    }
  }

  /**
   * Charges the next record's payload to the read pacer before reading it. The pacer may block, so
   * it runs without the journal's read lock: a writer waiting for the lock, such as compaction on
   * the Raft thread, would otherwise wait for the pacer too. The record may change before it is
   * read, e.g. by a truncation, in which case the charge is only an estimate.
   */
  private void paceNextRecord(final IntConsumer pacer) {
    final int payloadLength;
    final var stamp = journal.acquireReadlock();
    try {
      payloadLength = unsafeHasNext() ? currentReader.peekNextPayloadLength() : 0;
    } finally {
      journal.releaseReadlock(stamp);
    }
    int paced = 0;
    while (paced < payloadLength) {
      final int chunk = Math.min(readPacerChunkBytes, payloadLength - paced);
      pacer.accept(chunk);
      paced += chunk;
    }
  }

  @Override
  public long skipNext() {
    final var stamp = journal.acquireReadlock();
    try {
      if (!unsafeHasNext()) {
        throw new NoSuchElementException();
      }
      return currentReader.skipNext().asqn();
    } finally {
      journal.releaseReadlock(stamp);
    }
  }

  private JournalRecord unsafeNext() throws NoSuchElementException {
    if (!unsafeHasNext()) {
      throw new NoSuchElementException();
    }

    return currentReader.next();
  }

  @Override
  public long seek(final long index) {
    try (final var ignored = metrics.observeSeekLatency()) {
      final var stamp = journal.acquireReadlock();
      try {
        // If the current segment is not open, it has been replaced. Reset the segments.
        return unsafeSeek(index);
      } finally {
        journal.releaseReadlock(stamp);
      }
    }
  }

  @Override
  public long seekToFirst() {
    try (final var ignored = metrics.observeSeekLatency()) {
      final var stamp = journal.acquireReadlock();
      try {
        return unsafeSeekToFirst();
      } finally {
        journal.releaseReadlock(stamp);
      }
    }
  }

  @Override
  public long seekToLast() {
    try (final var ignored = metrics.observeSeekLatency()) {
      final var stamp = journal.acquireReadlock();
      try {
        return unsafeSeekToLast();
      } finally {
        journal.releaseReadlock(stamp);
      }
    }
  }

  @Override
  public long seekToAsqn(final long asqn) {
    return seekToAsqn(asqn, journal.getLastIndex());
  }

  @Override
  public long seekToAsqn(final long asqn, final long indexUpperBound) {
    try (final var ignored = metrics.observeSeekLatency()) {
      final var stamp = journal.acquireReadlock();
      try {
        final var journalIndex = journal.getJournalIndex();
        final var index = journalIndex.lookupAsqn(asqn, indexUpperBound);

        // depending on the type of index, it's possible there is no ASQN indexed, in which case
        // start from the beginning
        if (index == null) {
          unsafeSeekToFirst();
        } else {
          unsafeSeek(index);
        }

        // potential beneficiary of a peek() call, which would avoid the duplicate seek or
        // being at the second position if the first entry has a greater ASQN; records are only
        // skipped, so their payloads are neither read nor checksummed
        RecordData record = null;
        while (unsafeHasNext()) {
          final var currentRecord = currentReader.skipNext();
          if (currentRecord.index() > indexUpperBound) {
            break;
          }
          if (currentRecord.asqn() <= asqn && currentRecord.asqn() != ASQN_IGNORE) {
            record = currentRecord;
          } else if (currentRecord.asqn() >= asqn) {
            break;
          }
        }

        // if the journal was empty, the reader will be at the beginning of the log
        // if the journal only contained entries with ASQN greater than the one requested, then seek
        // back to the beginning
        if (record == null) {
          return unsafeSeekToFirst();
        }

        // This is needed so that the next() returns the correct record
        // TODO: Remove the duplicate seek. https://github.com/zeebe-io/zeebe/issues/6223
        return unsafeSeek(record.index());
      } finally {
        journal.releaseReadlock(stamp);
      }
    }
  }

  @Override
  public long getNextIndex() {
    return currentReader.getNextIndex();
  }

  @Override
  public long bytesUntilEnd() {
    // Prevent segments from being removed or closed while traversing them.
    // This lock does not serialize with appends, so getting a consistent view requires appropriate
    // thread confinement.
    final var stamp = journal.acquireReadlock();
    try {
      return unsafeBytesUntilEnd();
    } finally {
      journal.releaseReadlock(stamp);
    }
  }

  private long unsafeBytesUntilEnd() {
    long bytes = (long) currentSegment.appendedBytes() - currentReader.getOffsetInSegment();
    Segment next = journal.getNextSegment(currentSegment.index());
    while (next != null) {
      bytes += next.appendedBytes();
      next = journal.getNextSegment(next.index());
    }
    return Math.max(0, bytes);
  }

  @Override
  public long bytesUntilIndex(final long inclusiveEndIndex) {
    final var stamp = journal.acquireReadlock();
    try {
      // A truncation since the last read may have replaced records this reader already passed, so
      // measure from where the next read continues rather than from the stale position.
      applyPendingTruncation();
      if (inclusiveEndIndex == Long.MAX_VALUE) {
        return unsafeBytesUntilEnd();
      }
      if (getNextIndex() > inclusiveEndIndex || !currentSegment.isOpen()) {
        return 0L;
      }
      long bytes = 0L;
      Segment segment = currentSegment;
      long startOffset = currentReader.getOffsetInSegment();
      while (segment != null) {
        final Segment next = journal.getNextSegment(segment.index());
        if (next != null && next.index() <= inclusiveEndIndex) {
          bytes += Math.max(0L, (long) segment.appendedBytes() - startOffset);
          segment = next;
          startOffset = 0L;
        } else {
          final long endOffset = offsetAfterIndex(segment, inclusiveEndIndex);
          bytes += Math.max(0L, endOffset - startOffset);
          break;
        }
      }
      return Math.max(0L, bytes);
    } finally {
      journal.releaseReadlock(stamp);
    }
  }

  @Override
  public void setReadPacer(final int chunkSizeBytes, final @Nullable IntConsumer beforeChunkRead) {
    readPacerChunkBytes = chunkSizeBytes;
    readPacer = chunkSizeBytes > 0 ? beforeChunkRead : null;
  }

  /**
   * Returns the offset right after the record with {@code inclusiveEndIndex} in {@code segment}.
   * Seeking only skips records, so this reads their metadata but never their payloads. The
   * segment's appended bytes are no shortcut: a concurrent append can advance them before the last
   * index.
   */
  private static long offsetAfterIndex(final Segment segment, final long inclusiveEndIndex) {
    final SegmentReader probe = segment.createReader();
    try {
      probe.seek(inclusiveEndIndex + 1L);
      return probe.getOffsetInSegment();
    } finally {
      probe.close();
    }
  }

  @Override
  public void close() {
    currentReader.close();
    journal.closeReader(this);
  }

  long unsafeSeek(final long index) {
    discardPendingTruncation();
    if (!currentSegment.isOpen()) {
      unsafeSeekToFirst();
    }

    if (index < currentReader.getNextIndex()) {
      rewind(index);
    } else if (index > currentReader.getNextIndex()) {
      forward(index);
    } else {
      currentReader.seek(index);
    }

    return getNextIndex();
  }

  private long unsafeSeekToFirst() {
    discardPendingTruncation();
    replaceCurrentSegment(journal.getFirstSegment());
    return journal.getFirstIndex();
  }

  /** An explicit seek positions the reader itself, so there is nothing left to rewind. */
  private void discardPendingTruncation() {
    pendingTruncationIndex = NO_TRUNCATION;
  }

  private long unsafeSeekToLast() {
    replaceCurrentSegment(journal.getLastSegment());
    unsafeSeek(journal.getLastIndex());

    return journal.getLastIndex();
  }

  /** Rewinds the journal to the given index. */
  private void rewind(final long index) {
    if (currentSegment.index() >= index) {
      final long lookupIndex = index == Long.MIN_VALUE ? index : index - 1; // avoid underflow
      final Segment segment = journal.getSegment(lookupIndex);
      if (segment != null) {
        replaceCurrentSegment(segment);
      }
    }

    currentReader.seek(index);
  }

  /** Fast forwards the journal to the given index. */
  private void forward(final long index) {
    // skip to the correct segment if there is one
    if (!currentSegment.equals(journal.getLastSegment())) {
      final Segment segment = journal.getSegment(index);
      if (segment != null && !segment.equals(currentSegment)) {
        replaceCurrentSegment(segment);
      }
    }

    currentReader.seek(index);
  }

  /**
   * Records that everything after the given index was deleted. The reader position is left
   * untouched: it is only ever moved by the thread that reads, in {@link
   * #applyPendingTruncation()}. Moving it here would close the segment reader that keeps the
   * truncated records mapped, while the thread that reads may still be using them.
   */
  void onTruncatedAfter(final long index) {
    pendingTruncationIndex = index;
  }

  /**
   * Seeks this reader back to the truncation point if it is positioned after it. Records above that
   * point are gone, so a reader that read past it must not continue where it was, and a reader that
   * sits at the start of a segment the truncation deleted has to re-attach to a live segment.
   */
  private void applyPendingTruncation() {
    final var truncationIndex = pendingTruncationIndex;
    if (truncationIndex == NO_TRUNCATION) {
      return;
    }

    pendingTruncationIndex = NO_TRUNCATION;
    if (getNextIndex() > truncationIndex) {
      unsafeSeek(truncationIndex + 1);
    }
  }

  private boolean unsafeHasNext() {
    applyPendingTruncation();

    if (!currentReader.hasNext()) {
      if (!currentSegment.isOpen()) {
        // When the segment has been deleted concurrently, we do not want to allow the readers to
        // read further until the reader is reset.
        return false;
      }

      final Segment nextSegment = journal.getNextSegment(currentSegment.index());
      if (nextSegment != null && nextSegment.index() == getNextIndex()) {
        replaceCurrentSegment(nextSegment);
        return currentReader.hasNext();
      }
      return false;
    }
    return true;
  }

  private void replaceCurrentSegment(final Segment nextSegment) {
    if (currentSegment.equals(nextSegment)) {
      currentReader.reset();
      return;
    }

    currentReader.close();
    currentSegment = nextSegment;
    currentReader = currentSegment.createReader();
  }
}
