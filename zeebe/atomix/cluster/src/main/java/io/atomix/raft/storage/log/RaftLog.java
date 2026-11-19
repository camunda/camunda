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
package io.atomix.raft.storage.log;

import static io.camunda.zeebe.journal.file.SegmentedJournal.ASQN_IGNORE;

import io.atomix.raft.metrics.RaftLogMetrics;
import io.atomix.raft.protocol.PersistedRaftRecord;
import io.atomix.raft.protocol.ReplicatableJournalRecord;
import io.atomix.raft.storage.log.RaftLogFlusher.Factory;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.atomix.raft.storage.serializer.RaftEntrySerializer;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.journal.JournalException.SyncFailed;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.SegmentInfo;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.Closeable;
import java.util.Objects;
import java.util.function.Consumer;
import org.agrona.CloseHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Raft log. */
public final class RaftLog implements Closeable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RaftLog.class);

  private final RaftEntrySerializer serializer = new RaftEntrySBESerializer();
  private final Journal journal;
  private final RaftLogFlusher flusher;
  private final RaftLogMetrics metrics;
  private IndexedRaftLogEntry lastAppendedEntry;
  private volatile long commitIndex;
  private volatile Consumer<Throwable> storageFailureListener = error -> {};

  RaftLog(final Journal journal, final RaftLogFlusher flusher, final RaftLogMetrics metrics) {
    this.journal = journal;
    this.flusher = flusher;
    this.metrics = metrics;
  }

  /**
   * Returns a new Raft log builder.
   *
   * @return A new Raft log builder.
   */
  public static RaftLogBuilder builder(final MeterRegistry meterRegistry) {
    return new RaftLogBuilder(meterRegistry);
  }

  /**
   * Opens the reader that can read both committed and uncommitted entries.
   *
   * @return the reader
   */
  public RaftLogReader openUncommittedReader() {
    return new RaftLogUncommittedReader(journal.openReader());
  }

  /**
   * Opens the reader that can only read committed entries.
   *
   * @return the reader
   */
  public RaftLogReader openCommittedReader() {
    return new RaftLogCommittedReader(this, new RaftLogUncommittedReader(journal.openReader()));
  }

  /**
   * Opens a reader that can only read committed entries, and that fails with a {@link
   * io.camunda.zeebe.journal.CorruptedJournalException} instead of reporting the end of the log
   * when a committed entry cannot be read back.
   *
   * @return the reader
   */
  public RaftLogReader openCommittedReaderFailingOnMissingEntries() {
    return new RaftLogCommittedReader(
        this, new RaftLogUncommittedReader(journal.openReader()), true);
  }

  void onMissingCommittedEntry() {
    metrics.observeMissingCommittedEntry();
  }

  public boolean isOpen() {
    return journal.isOpen();
  }

  /**
   * Compacts the journal up to the given index.
   *
   * <p>The semantics of compaction are not specified by this interface.
   *
   * @param index The index up to which to compact the journal.
   * @return true if anything was deleted, false otherwise
   */
  public boolean deleteUntil(final long index) {
    try {
      return journal.deleteUntil(index);
    } catch (final SyncFailed e) {
      reportStorageFailure(e);
      throw e;
    }
  }

  /**
   * Returns the Raft log commit index.
   *
   * @return The Raft log commit index.
   */
  public long getCommitIndex() {
    return commitIndex;
  }

  /**
   * Commits entries up to the given index.
   *
   * @param index The index up to which to commit entries.
   */
  public void setCommitIndex(final long index) {
    commitIndex = index;
  }

  public boolean flushesDirectly() {
    return flusher.isDirect();
  }

  public long getFirstIndex() {
    return journal.getFirstIndex();
  }

  public long getLastIndex() {
    return journal.getLastIndex();
  }

  public IndexedRaftLogEntry getLastEntry() {
    if (lastAppendedEntry == null) {
      readLastEntry();
    }

    return lastAppendedEntry;
  }

  private void readLastEntry() {
    try (final var reader = openUncommittedReader()) {
      reader.seekToLast();
      if (reader.hasNext()) {
        lastAppendedEntry = reader.next();
      }
    }
  }

  public boolean isEmpty() {
    return journal.isEmpty();
  }

  public IndexedRaftLogEntry append(final RaftLogEntry entry) {
    final JournalRecord journalRecord;
    try {
      journalRecord =
          journal.append(
              entry.getLowestAsqn().orElse(ASQN_IGNORE),
              entry.entry().toSerializable(entry.term(), serializer));
    } catch (final SyncFailed e) {
      reportStorageFailure(e);
      throw e;
    }

    lastAppendedEntry = new IndexedRaftLogEntryImpl(entry.term(), entry.entry(), journalRecord);
    return lastAppendedEntry;
  }

  public IndexedRaftLogEntry append(final PersistedRaftRecord entry) {
    try {
      journal.append(entry);
    } catch (final SyncFailed e) {
      reportStorageFailure(e);
      throw e;
    }

    final RaftLogEntry raftEntry = serializer.readRaftLogEntry(entry.data());
    lastAppendedEntry = new IndexedRaftLogEntryImpl(entry.term(), raftEntry.entry(), entry);
    return lastAppendedEntry;
  }

  public IndexedRaftLogEntry append(final ReplicatableJournalRecord entry) {
    final JournalRecord writtenRecord;
    try {
      writtenRecord = journal.append(entry.checksum(), entry.serializedJournalRecord());
    } catch (final SyncFailed e) {
      reportStorageFailure(e);
      throw e;
    }

    final RaftLogEntry raftEntry = serializer.readRaftLogEntry(writtenRecord.data());
    lastAppendedEntry = new IndexedRaftLogEntryImpl(entry.term(), raftEntry.entry(), writtenRecord);
    return lastAppendedEntry;
  }

  public void reset(final long index) {
    if (index < commitIndex) {
      throw new IllegalStateException(
          String.format(
              """
               Expected to delete index after %d, but it is lower than the commit index %d.\
               Deleting committed entries can lead to inconsistencies and is prohibited.\
               This can happen if a quorum of nodes has experienced data loss and became leader.\
               This situation probably requires manual intervention to resume operations""",
              index, commitIndex));
    }
    try {
      journal.reset(index);
    } catch (final JournalException e) {
      reportStorageFailure(e);
      throw e;
    } finally {
      // a failed reset can leave a prefix of the log, without the last entry
      lastAppendedEntry = null;
    }
  }

  public void deleteAfter(final long index) throws FlushException {
    if (index < commitIndex) {
      throw new IllegalStateException(
          String.format(
              """
                 Expected to delete index after %d, but it is lower than the commit index %d.\
                 Deleting committed entries can lead to inconsistencies and is prohibited.\
               This can happen if a quorum of nodes has experienced data loss and became leader.\
               This situation probably requires manual intervention to resume operations""",
              index, commitIndex));
    }
    try {
      journal.deleteAfter(index);
    } catch (final JournalException e) {
      reportStorageFailure(e);
      throw e;
    }
    lastAppendedEntry = null;

    // we have to flush here to ensure the truncated log is represented properly
    flush();
  }

  /**
   * Flushes the underlying journal using the configured flushing strategy. For guarantees, refer to
   * the configured {@link RaftLogFlusher}.
   */
  public void flush() throws FlushException {
    try {
      flusher.flush(journal);
    } catch (final FlushException e) {
      reportStorageFailure(e);
      throw e;
    }
  }

  /**
   * Sets the listener to notify when a write to the journal may not have reached the disk: a flush
   * failed, including a delayed one, or syncing a write failed. The journal rejects every later
   * write and flush, but the caller that gets the failure may not propagate it, e.g. when it runs
   * in a future's callback; the listener always learns of it.
   *
   * @param listener called with the failure, possibly from another thread
   */
  public void setStorageFailureListener(final Consumer<Throwable> listener) {
    storageFailureListener = Objects.requireNonNull(listener, "must specify a listener");
    flusher.setAsyncFailureListener(listener);
  }

  private void reportStorageFailure(final Throwable failure) {
    storageFailureListener.accept(failure);
  }

  /**
   * Flushes the underlying journal in a blocking, synchronous way. When this returns, it is
   * guaranteed that any appended data since the last flush is persisted on disk.
   *
   * <p>NOTE: this bypasses the configured flushing strategy, and is meant to be used when certain
   * guarantees are required.
   */
  public void forceFlush() throws FlushException {
    try {
      Factory.DIRECT.flush(journal);
    } catch (final FlushException e) {
      reportStorageFailure(e);
      throw e;
    }
  }

  @Override
  public void close() {
    // Close the flusher first: closing the journal flushes it, which must not race with a delayed
    // flush. Closing the flusher waits for a delayed flush that is already running.
    CloseHelper.closeAll(
        error -> LOGGER.warn("Unexpected error while closing the Raft log", error),
        flusher,
        journal);
  }

  @Override
  public String toString() {
    return "RaftLog{"
        + "journal="
        + journal
        + ", serializer="
        + serializer
        + ", lastAppendedEntry="
        + lastAppendedEntry
        + ", commitIndex="
        + commitIndex
        + '}';
  }

  public SegmentInfo getTailSegments(final long index) {
    return journal.getTailSegments(index);
  }
}
