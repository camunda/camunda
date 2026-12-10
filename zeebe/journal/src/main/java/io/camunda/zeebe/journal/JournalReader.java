/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.journal;

import java.util.Iterator;
import java.util.function.IntConsumer;
import org.jspecify.annotations.Nullable;

public interface JournalReader extends Iterator<JournalRecord>, AutoCloseable {

  /**
   * Seek to a record at the given index. if seek(index) return true, {@link JournalReader#next()}
   * should return a record at index.
   *
   * <p>If the journal is empty, it will return {@link Journal#getFirstIndex()}, but it should not
   * do anything.
   *
   * <p>If the index is less than {@link Journal#getFirstIndex()}, {@link JournalReader#next()}
   * should return a record at index {@link Journal#getFirstIndex()}.
   *
   * <p>If the index is greater than {@link Journal#getLastIndex()}, the read is positioned past the
   * end of the journal, such that {@link JournalReader#hasNext()} will return false. In this case,
   * the returned index would be {@code {@link Journal#getLastIndex()} + 1}.
   *
   * <p>Callers are expected to call {@link #hasNext()} after a seek, regardless of the result
   * returned.
   *
   * @param index the index to seek to.
   * @return the index of the next record to be read
   */
  long seek(long index);

  /**
   * Seek to the first index of the journal. The index returned is that of the record which would be
   * returned by calling {@link #next()}.
   *
   * <p>Equivalent to calling seek(journal.getFirstIndex()).
   *
   * <p>Callers are expected to call {@link #hasNext()} after a seek, regardless of the result
   * returned.
   *
   * <p>If the journal is empty, then the index returned is the {@link Journal#getFirstIndex()}.
   *
   * @return the first index of the journal
   */
  long seekToFirst();

  /**
   * Seek to the last index of the journal. The index returned is that of the record which would be
   * returned by calling {@link #next()}.
   *
   * <p>Equivalent to calling seek(journal.getLastIndex()).
   *
   * <p>Callers are expected to call {@link #hasNext()} after a seek, regardless of the result
   * returned.
   *
   * <p>If the journal is empty, then the index returned is the {@link Journal#getLastIndex()},
   * which may be lower than {@link Journal#getFirstIndex()}.
   *
   * @return the last index of the journal
   */
  long seekToLast();

  /**
   * Seek to a record with the highest ASQN less than or equal to the given {@code asqn}.
   *
   * <p>If there are no records with a lower or equal ASQN, then the reader will be positioned at
   * the beginning of the record. That is it behaves as if {@link JournalReader#seekToFirst()}. In
   * this case it's possible that the next record has an ASQN of {@code -1}, as not all records have
   * an ASQN assigned.
   *
   * <p>Callers are expected to call {@link #hasNext()} after a seek, regardless of the result
   * returned.
   *
   * <p>The index returned is that of a valid record, or if the journal is empty, {@link
   * Journal#getFirstIndex()}.
   *
   * @param asqn application sequence number to seek
   * @return the index of the record that will be returned by {@link #next()}
   */
  long seekToAsqn(long asqn);

  /**
   * Seek to a record with the highest ASQN less than or equal to the given {@code asqn}, with the
   * restriction that it seeks to a record with index less than or equal to the given
   * indexUpperBound.
   *
   * <p>Otherwise, the semantics is similar to {@code seekToAsqn(asqn)}
   *
   * @param asqn application sequence number to seek
   * @param indexUpperBound the index until which it seeks
   * @return the index of the record that will be returned by {@link #next()}
   */
  long seekToAsqn(long asqn, long indexUpperBound);

  /** Get the index of the next record to be read. */
  long getNextIndex();

  /**
   * Moves past the next record like {@link #next()}. Implementations that can, e.g. {@code
   * SegmentedJournalReader}, read only the record's index and ASQN, so its payload is neither read
   * nor verified; the default implementation reads the whole record.
   *
   * @return the skipped record's ASQN
   * @throws java.util.NoSuchElementException if there is no next record
   */
  default long skipNext() {
    return next().asqn();
  }

  /**
   * Returns the total bytes of journal records between the reader's current position and the end of
   * the journal.
   *
   * <p>This method does not serialize with journal appends (which do not take a lock). The caller
   * must ensure that the journal is not concurrently modified (e.g. through thread confinement).
   *
   * @return the bytes between the reader and the end of the journal (non-negative)
   */
  long bytesUntilEnd();

  /**
   * Returns the total bytes of journal records between the reader's current position and {@code
   * inclusiveEndIndex} (inclusive), ignoring any records after it, e.g. uncommitted ones. {@code
   * Long.MAX_VALUE} counts through the end of the journal, like {@link #bytesUntilEnd()}.
   *
   * <p>The default implementation reads every record up to {@code inclusiveEndIndex} and then seeks
   * back to where the reader was. Implementations that can measure records without reading them,
   * e.g. {@code SegmentedJournalReader}, override it.
   *
   * <p>The same thread-confinement caveat as for {@link #bytesUntilEnd()} applies.
   *
   * @param inclusiveEndIndex the index of the last record to count
   * @return the bytes from the reader's current position through {@code inclusiveEndIndex}
   *     (non-negative)
   */
  default long bytesUntilIndex(final long inclusiveEndIndex) {
    // Lets the reader apply a pending rewind, e.g. after a truncation replaced records it already
    // read, so the measurement starts and the reader ends up where the next read continues.
    final boolean hasRecords = hasNext();
    if (inclusiveEndIndex == Long.MAX_VALUE) {
      return bytesUntilEnd();
    }
    if (!hasRecords) {
      return 0L;
    }
    final long savedNextIndex = getNextIndex();
    long bytes = 0L;
    try {
      while (getNextIndex() <= inclusiveEndIndex && hasNext()) {
        bytes += next().size();
      }
    } finally {
      seek(savedNextIndex);
    }
    return bytes;
  }

  /**
   * Installs an optional pacer invoked before each record is read, with the record's payload length
   * split into chunks of at most {@code chunkSizeBytes}. The pacer may block: it never runs while
   * the reader holds a journal lock. Pass {@code null} or a non-positive {@code chunkSizeBytes} to
   * disable pacing.
   */
  default void setReadPacer(
      final int chunkSizeBytes, final @Nullable IntConsumer beforeChunkRead) {}

  @Override
  void close();
}
