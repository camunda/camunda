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

import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.atomix.raft.storage.serializer.RaftEntrySerializer;
import io.camunda.zeebe.journal.CorruptedJournalException.MissingRecord;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import java.util.NoSuchElementException;

/**
 * Raft log reader that reads both committed and uncommitted entries. This reader is supposed to be
 * only used internally in raft. The reader is not thread safe with a concurrent writer.
 */
public class RaftLogUncommittedReader implements RaftLogReader {
  private final JournalReader journalReader;
  private final RaftLog log;
  private final boolean failOnMissingEntry;
  private final RaftEntrySerializer serializer = new RaftEntrySBESerializer();

  RaftLogUncommittedReader(final RaftLog log, final JournalReader journalReader) {
    this(log, journalReader, false);
  }

  RaftLogUncommittedReader(
      final RaftLog log, final JournalReader journalReader, final boolean failOnMissingEntry) {
    this.log = log;
    this.journalReader = journalReader;
    this.failOnMissingEntry = failOnMissingEntry;
  }

  @Override
  public boolean hasNext() {
    final var hasNext = journalReader.hasNext();
    if (hasNext || !failOnMissingEntry) {
      return hasNext;
    }
    final var index = getNextIndex();
    if (!log.isWithinBounds(index)) {
      return false;
    }

    log.failIfEntryIsMissing(index);
    // The entry survived compaction, but the reader's previous segment did not.
    return journalReader.seek(index) == index && journalReader.hasNext();
  }

  @Override
  public IndexedRaftLogEntry next() {
    if (!hasNext()) {
      throw new NoSuchElementException();
    }

    final JournalRecord journalRecord = journalReader.next();
    final RaftLogEntry entry = serializer.readRaftLogEntry(journalRecord.data());

    return new IndexedRaftLogEntryImpl(entry.term(), entry.entry(), journalRecord);
  }

  @Override
  public long reset() {
    return journalReader.seekToFirst();
  }

  @Override
  public long seek(final long index) {
    try {
      return journalReader.seek(index);
    } catch (final MissingRecord e) {
      checkMissingRecord(e);
      return e.index();
    }
  }

  public long getNextIndex() {
    return journalReader.getNextIndex();
  }

  @Override
  public long seekToLast() {
    try {
      return journalReader.seekToLast();
    } catch (final MissingRecord e) {
      checkMissingRecord(e);
      return journalReader.seekToLast();
    }
  }

  private void checkMissingRecord(final MissingRecord failure) {
    if (!failOnMissingEntry) {
      throw failure;
    }
    log.failIfEntryIsMissing(failure.index());
  }

  @Override
  public long seekToAsqn(final long asqn) {
    return journalReader.seekToAsqn(asqn);
  }

  @Override
  public long bytesUntilEnd() {
    return journalReader.bytesUntilEnd();
  }

  @Override
  public void close() {
    journalReader.close();
  }

  public long seekToAsqn(final long asqn, final long indexUpperBound) {
    return journalReader.seekToAsqn(asqn, indexUpperBound);
  }
}
