/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.storage.log;

import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.CorruptedJournalException.MissingRecord;

/**
 * Reads the entries a leader replicates to a member. Where the reader it wraps has nothing to read,
 * this one tells the end of the log apart from an entry the log holds but cannot return, and fails
 * on the latter instead of reporting the end of the log.
 *
 * <p>The legitimate ends are the end of the log, entries compacted away, a log reset for a
 * snapshot, and for a committed reader the commit index. A committed reader stops at a missing
 * entry after the commit index without failing, and fails once the commit index reaches it.
 */
public final class RaftLogReplicationReader implements RaftLogReader {
  private final RaftLog log;
  private final RaftLogReader reader;
  private final boolean committedOnly;
  // the index of the entry the reader reads next
  private long nextIndex;

  /**
   * @param reader the reader to read the entries with
   * @param committedOnly whether the reader only reads up to the commit index
   */
  public RaftLogReplicationReader(
      final RaftLog log, final RaftLogReader reader, final boolean committedOnly) {
    this.log = log;
    this.reader = reader;
    this.committedOnly = committedOnly;
  }

  /**
   * @throws CorruptedJournalException when the log holds the next entry, but cannot return it
   */
  @Override
  public boolean hasNext() {
    if (reader.hasNext()) {
      return true;
    }

    if ((committedOnly && nextIndex > log.getCommitIndex())
        || nextIndex < log.getFirstIndex()
        || nextIndex > log.getLastIndex()) {
      return false;
    }

    failIfEntryIsMissing(nextIndex);

    // the entry is there: the reader's segment was compacted, and it only moves on after a seek
    nextIndex = reader.seek(nextIndex);
    return reader.hasNext();
  }

  @Override
  public IndexedRaftLogEntry next() {
    final var entry = reader.next();
    nextIndex = entry.index() + 1;
    return entry;
  }

  @Override
  public long reset() {
    nextIndex = reader.reset();
    return nextIndex;
  }

  /**
   * @throws CorruptedJournalException when the seek stops at an entry that is missing
   */
  @Override
  public long seek(final long index) {
    try {
      nextIndex = reader.seek(index);
    } catch (final MissingRecord e) {
      nextIndex = e.index();
      failIfEntryIsMissing(nextIndex);
      // the entry is there after all: the log was compacted or reset while the reader walked it
      return nextIndex;
    }

    // a committed reader stops at a missing entry without failing
    if (nextIndex <= index && !reader.hasNext()) {
      failIfEntryIsMissing(nextIndex);
    }
    return nextIndex;
  }

  /**
   * @throws CorruptedJournalException when the seek stops at an entry that is missing
   */
  @Override
  public long seekToLast() {
    try {
      nextIndex = reader.seekToLast();
    } catch (final MissingRecord e) {
      failIfEntryIsMissing(e.index());
      // the entry is there after all: the log was compacted or reset while the reader walked it
      nextIndex = reader.seekToLast();
    }
    return nextIndex;
  }

  @Override
  public long seekToAsqn(final long asqn) {
    nextIndex = reader.seekToAsqn(asqn);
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

  /**
   * A committed reader ends at the commit index, so an entry after it is not missing yet. Every
   * other reader reads the whole log, where any entry it cannot read is missing.
   */
  private void failIfEntryIsMissing(final long index) {
    if (committedOnly) {
      log.failIfCommittedEntryIsMissing(index);
    } else {
      log.failIfEntryIsMissing(index);
    }
  }
}
