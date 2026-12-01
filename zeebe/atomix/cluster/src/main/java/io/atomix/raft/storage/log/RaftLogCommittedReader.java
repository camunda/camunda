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

import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.atomix.raft.storage.serializer.RaftEntrySerializer;
import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.CorruptedJournalException.MissingRecord;
import java.util.NoSuchElementException;

/** Raft log reader that reads only committed entries. */
public class RaftLogCommittedReader implements RaftLogReader {
  private final RaftLog log;
  private final RaftEntrySerializer serializer = new RaftEntrySBESerializer();

  // NOTE: nextIndex is only used if the reader is in commit mode, hence why it's not subject to
  // inconsistencies when the log is truncated/compacted/etc.
  private long nextIndex;
  private final RaftLogUncommittedReader reader;
  private final boolean failOnMissingCommittedEntry;

  RaftLogCommittedReader(final RaftLog log, final RaftLogUncommittedReader reader) {
    this(log, reader, false);
  }

  /**
   * @param failOnMissingCommittedEntry whether {@link #hasNext()} throws a {@link
   *     CorruptedJournalException} when the log cannot return an entry at or below the commit
   *     index, instead of reporting the end of the log
   */
  RaftLogCommittedReader(
      final RaftLog log,
      final RaftLogUncommittedReader reader,
      final boolean failOnMissingCommittedEntry) {
    this.log = log;
    this.reader = reader;
    this.failOnMissingCommittedEntry = failOnMissingCommittedEntry;
    nextIndex = log.getFirstIndex();
  }

  @Override
  public boolean hasNext() {
    final long commitIndex = log.getCommitIndex();
    if (nextIndex > commitIndex) {
      return false;
    }
    if (reader.hasNext()) {
      return true;
    }
    if (failOnMissingCommittedEntry) {
      log.failIfCommittedEntryIsMissing(nextIndex);
    }
    return false;
  }

  /**
   * A seek to an ASQN reads on until it finds an entry with a higher one, and takes a missing entry
   * for the end of the log, which leaves this reader at an earlier entry than the one asked for.
   * Reads the same entries again to tell the two apart.
   *
   * <p>The reader that does so is itself left behind when the log is compacted or reset while it
   * reads, so where it stops is looked up once more with a new reader.
   */
  private void failIfSeekStoppedAtMissingEntry(final long asqn, final long commitIndex) {
    try (final var probe = log.openUncommittedReader()) {
      long index;
      try {
        index = probe.seek(nextIndex);
      } catch (final MissingRecord e) {
        throw log.missingCommittedEntry(e.index());
      }
      while (index <= commitIndex) {
        if (!probe.hasNext()) {
          log.failIfCommittedEntryIsMissing(index);
          return;
        }
        final var entry = probe.next();
        if (entry.isApplicationEntry() && entry.getApplicationEntry().lowestPosition() > asqn) {
          return;
        }
        index = entry.index() + 1;
      }
    } catch (final NoSuchElementException e) {
      // compacted or reset between hasNext and next, so nothing is missing
    }
  }

  @Override
  public IndexedRaftLogEntry next() {
    if (!hasNext()) {
      throw new NoSuchElementException();
    }

    final IndexedRaftLogEntry entry = reader.next();

    nextIndex = entry.index() + 1;
    return entry;
  }

  public long reset() {
    nextIndex = reader.reset();
    return nextIndex;
  }

  public long seek(final long index) {
    // allow seeking one past the commit index to simulate being at the end of the log
    final long upperBoundIndex = log.getCommitIndex() + 1;
    final long boundIndex = Math.min(index, upperBoundIndex);

    try {
      nextIndex = reader.seek(boundIndex);
    } catch (final MissingRecord e) {
      // stay at the unreadable entry the seek stopped at, so that hasNext reports it
      nextIndex = reader.getNextIndex();
    }
    return nextIndex;
  }

  public long seekToLast() {
    seek(log.getCommitIndex());
    return nextIndex;
  }

  public long seekToAsqn(final long asqn) {
    final long commitIndex = log.getCommitIndex();
    try {
      nextIndex = reader.seekToAsqn(asqn, commitIndex);
    } catch (final MissingRecord e) {
      // as for a seek to an index: the check below reports the entry the seek stopped at
      nextIndex = reader.getNextIndex();
    }
    if (failOnMissingCommittedEntry) {
      failIfSeekStoppedAtMissingEntry(asqn, commitIndex);
    }
    return nextIndex;
  }

  @Override
  public long bytesUntilEnd() {
    return reader.bytesUntilEnd();
  }

  @Override
  public void close() {
    reader.close();
  }
}
