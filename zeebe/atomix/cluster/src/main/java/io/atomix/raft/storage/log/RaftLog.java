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
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.atomix.raft.storage.serializer.RaftEntrySerializer;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.CorruptedJournalException.MissingRecord;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.SegmentInfo;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.Closeable;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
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
    return new RaftLogUncommittedReader(this, journal.openReader());
  }

  public RaftLogReader openUncommittedReplicationReader() {
    return newReplicationReader();
  }

  public RaftLogReader openCommittedReplicationReader() {
    return new RaftLogCommittedReader(this, newReplicationReader());
  }

  private RaftLogUncommittedReader newReplicationReader() {
    return new RaftLogUncommittedReader(this, journal.openReader(), true);
  }

  /**
   * Opens the reader that can only read committed entries.
   *
   * @return the reader
   */
  public RaftLogReader openCommittedReader() {
    return new RaftLogCommittedReader(
        this, new RaftLogUncommittedReader(this, journal.openReader()));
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
        this, new RaftLogUncommittedReader(this, journal.openReader()), true);
  }

  /**
   * To be called by a reader that has nothing to read at an index.
   *
   * @throws CorruptedJournalException when the log should contain a committed entry up to the
   *     index, but cannot return it; the failure names the first such entry
   */
  void failIfCommittedEntryIsMissing(final long index) {
    final var missingIndex = findMissingEntry(index);
    if (missingIndex.isPresent() && missingIndex.getAsLong() <= commitIndex) {
      throw missingCommittedEntry(missingIndex.getAsLong());
    }
  }

  /**
   * To be called by a reader that has nothing to read at an index, and that reads the entries the
   * log holds whether they are committed or not.
   *
   * <p>An appended entry is readable before the log counts it as written, and a restart ends the
   * log before an entry that was lost before it was flushed. So the log holds no gap that is not
   * corruption, committed or not.
   *
   * @throws CorruptedJournalException when the log should contain an entry up to the index, but
   *     cannot return it; the failure names the first such entry
   */
  void failIfEntryIsMissing(final long index) {
    final var missingIndex = findMissingEntry(index);
    if (missingIndex.isPresent()) {
      throw missingEntry(missingIndex.getAsLong());
    }
  }

  /**
   * Tells a missing entry apart from a reader that has nothing to read because it was left behind:
   * the segment it reads was compacted away, or the log was reset for a snapshot. Only a new reader
   * shows which one it is, and it does not move the reader that stopped, which stays where it is
   * until it is sought again.
   *
   * <p>The new reader stops before the index if the log ends there, and after it if the index is
   * compacted. The log can also be compacted or reset between the calls here, which is why the
   * first index is read last: it is then already past the index. It is read without the journal
   * lock, and is 0 while a reset has removed the segments but not yet added the new first one.
   *
   * <p>A reset may also start the log at the commit index, as a follower does before it appends the
   * entries from there on. The log is then empty at an index that is committed, which only the last
   * index tells apart from an entry that was appended and cannot be read back.
   */
  private OptionalLong findMissingEntry(final long index) {
    try (final var probe = openUncommittedReader()) {
      try {
        if (probe.seek(index) > index || probe.hasNext()) {
          return OptionalLong.empty();
        }
      } catch (final MissingRecord e) {
        return OptionalLong.of(e.index());
      }
      return isWithinBounds(index) ? OptionalLong.of(index) : OptionalLong.empty();
    }
  }

  boolean isWithinBounds(final long index) {
    final var firstIndex = getFirstIndex();
    return firstIndex > 0 && firstIndex <= index && index <= getLastIndex();
  }

  private CorruptedJournalException missingEntry(final long index) {
    if (index <= commitIndex) {
      return missingCommittedEntry(index);
    }
    return new CorruptedJournalException(
        "Expected to read the uncommitted entry at index %d (commit index %d, last index %d), but the log has no entry at that index"
            .formatted(index, commitIndex, getLastIndex()));
  }

  /** Counts the entry as missing and returns the failure for it. */
  CorruptedJournalException missingCommittedEntry(final long index) {
    metrics.observeMissingCommittedEntry();
    return new CorruptedJournalException(
        "Expected to read the committed entry at index %d (commit index %d), but the log has no entry at that index"
            .formatted(index, commitIndex));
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
    return journal.deleteUntil(index);
  }

  /**
   * If a force is in progress, schedule the retry on Raft before the next force starts. The
   * overlapping leader only calls flushSync for an already durable prefix, so it never waits for
   * that next force on the thread that must run the retry.
   */
  public boolean deferCompaction(final Executor raft, final Runnable retry) {
    return flusher instanceof final CoalescedFlusher coalesced
        && coalesced.deferCompaction(journal, raft, retry);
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

  /** Whether a durable flush can progress while the Raft thread continues replicating. */
  public boolean flushesAsynchronously() {
    return flusher instanceof CoalescedFlusher;
  }

  public long getFirstIndex() {
    return journal.getFirstIndex();
  }

  public long getLastIndex() {
    return journal.getLastIndex();
  }

  /** See {@link Journal#getLastFlushedIndex()}. */
  public long getLastFlushedIndex() {
    return journal.getLastFlushedIndex();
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
    final JournalRecord journalRecord =
        journal.append(
            entry.getLowestAsqn().orElse(ASQN_IGNORE),
            entry.entry().toSerializable(entry.term(), serializer));

    lastAppendedEntry = new IndexedRaftLogEntryImpl(entry.term(), entry.entry(), journalRecord);
    return lastAppendedEntry;
  }

  public IndexedRaftLogEntry append(final PersistedRaftRecord entry) {
    journal.append(entry);

    final RaftLogEntry raftEntry = serializer.readRaftLogEntry(entry.data());
    lastAppendedEntry = new IndexedRaftLogEntryImpl(entry.term(), raftEntry.entry(), entry);
    return lastAppendedEntry;
  }

  public IndexedRaftLogEntry append(final ReplicatableJournalRecord entry) {
    final var writtenRecord = journal.append(entry.checksum(), entry.serializedJournalRecord());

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
    flusher.onLogTruncation(index - 1);
    try {
      journal.reset(index);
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
    flusher.onLogTruncation(index);
    journal.deleteAfter(index);
    lastAppendedEntry = null;

    // Truncation changes the segment even when the retained index is already durable.
    // Don't let the coalesced flusher skip persisting that change.
    if (flushesAsynchronously()) {
      forceFlush();
    } else {
      flushSync(index);
    }
  }

  /**
   * Flushes the underlying journal at least up to the given index, using the configured flushing
   * strategy. For guarantees, refer to the configured {@link RaftLogFlusher}.
   *
   * @return a future which completes once the configured flusher's guarantees hold for the given
   *     index; it may complete on a different thread
   */
  public CompletableFuture<Void> flush(final long index) {
    return flusher.flush(journal, index);
  }

  /** Same as {@link #flush(long)}, but blocks until the flush completed. */
  public void flushSync(final long index) throws FlushException {
    try {
      flush(index).join();
    } catch (final CompletionException e) {
      if (e.getCause() instanceof final FlushException flushException) {
        throw flushException;
      }
      throw e;
    }
  }

  /**
   * Flushes the underlying journal in a blocking, synchronous way. When this returns, it is
   * guaranteed that any appended data since the last flush is persisted on disk.
   *
   * <p>NOTE: this bypasses the configured flushing strategy, and is meant to be used when certain
   * guarantees are required.
   */
  public void forceFlush() throws FlushException {
    journal.flush();
  }

  @Override
  public void close() {
    // Journal close waits for in-flight forces under its write lock. Stopping the worker first
    // could interrupt a metadata write and close the shared file channel before the final flush.
    CloseHelper.closeAll(
        error -> LOGGER.warn("Unexpected error while closing the Raft log", error),
        journal,
        flusher);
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
