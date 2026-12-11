/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import io.atomix.raft.RaftCommitListener;
import io.atomix.raft.protocol.PersistedRaftRecord;
import io.atomix.raft.protocol.ReplicatableJournalRecord;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.atomix.raft.storage.log.entry.RaftEntry;
import io.atomix.raft.storage.serializer.RaftEntrySerializer;
import io.camunda.zeebe.metadata.store.impl.entry.EntryCodec;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.agrona.MutableDirectBuffer;

/**
 * A log of the system partition that a test fills and commits by hand. Like the Raft log, its
 * reader only returns committed entries, and a reader that has reached the end returns more once
 * more is committed.
 */
final class FakeCommittedLog implements CommittedLog {

  private final List<IndexedRaftLogEntry> entries = new CopyOnWriteArrayList<>();
  private final List<RaftCommitListener> listeners = new CopyOnWriteArrayList<>();
  private volatile long commitIndex;
  private long sequence;
  private long firstIndex = 1;
  private boolean deferred;

  /**
   * Makes the next entry that is appended to an empty log the one at the index, like a log whose
   * start was compacted.
   */
  void startAt(final long index) {
    firstIndex = index;
  }

  /** Appends an application entry with the next sequence number and returns its index. */
  long append(final Entry entry) {
    return append(EntryCodec.encode(entry));
  }

  /** Appends an application entry with the next sequence number and returns its index. */
  long append(final byte[] data) {
    return append(++sequence, 1, data);
  }

  /** Appends an application entry with the sequence number and the term, like a leader does. */
  long append(final long sequenceNumber, final long term, final byte[] data) {
    final long index = firstIndex + entries.size();
    sequence = sequenceNumber;
    entries.add(new Fake(index, term, new Application(sequenceNumber, data)));
    return index;
  }

  /** Appends an entry that is not an application entry, like Raft's own entries. */
  long appendRaftEntry() {
    return appendRaftEntry(1);
  }

  /** Appends an entry that is not an application entry, in the term. */
  long appendRaftEntry(final long term) {
    final long index = firstIndex + entries.size();
    entries.add(new Fake(index, term, null));
    return index;
  }

  /** The number of entries in the log, committed or not. */
  int size() {
    return entries.size();
  }

  /** Commits everything up to the index and tells the listeners. */
  void commit(final long index) {
    commitIndex = index;
    if (deferred) {
      return;
    }
    listeners.forEach(listener -> listener.onCommit(index));
  }

  /** Commits without telling the listeners, so that a reader does not see the entries yet. */
  void deferNotifications() {
    deferred = true;
  }

  /** Tells the listeners about what was committed while they were not told. */
  void notifyListeners() {
    deferred = false;
    final var index = commitIndex;
    listeners.forEach(listener -> listener.onCommit(index));
  }

  void commitAll() {
    commit(firstIndex + entries.size() - 1);
  }

  boolean hasListeners() {
    return !listeners.isEmpty();
  }

  @Override
  public RaftLogReader openReader() {
    return new Reader();
  }

  @Override
  public void addCommitListener(final RaftCommitListener listener) {
    listeners.add(listener);
  }

  @Override
  public void removeCommitListener(final RaftCommitListener listener) {
    listeners.remove(listener);
  }

  private final class Reader implements RaftLogReader {

    private int next;

    @Override
    public boolean hasNext() {
      return next < entries.size() && entries.get(next).index() <= commitIndex;
    }

    @Override
    public IndexedRaftLogEntry next() {
      return entries.get(next++);
    }

    @Override
    public long reset() {
      next = 0;
      return 1;
    }

    @Override
    public long seek(final long index) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long seekToLast() {
      throw new UnsupportedOperationException();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long bytesUntilEnd() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }

  private record Application(long sequence, byte[] data) implements ApplicationEntry {

    @Override
    public long lowestPosition() {
      return sequence;
    }

    @Override
    public long highestPosition() {
      return sequence;
    }

    @Override
    public BufferWriter dataWriter() {
      return new BufferWriter() {
        @Override
        public int getLength() {
          return data.length;
        }

        @Override
        public int write(final MutableDirectBuffer buffer, final int offset) {
          buffer.putBytes(offset, data);
          return data.length;
        }
      };
    }

    @Override
    public BufferWriter toSerializable(final long term, final RaftEntrySerializer serializer) {
      throw new UnsupportedOperationException();
    }
  }

  private record Fake(long index, long term, ApplicationEntry application)
      implements IndexedRaftLogEntry {

    @Override
    public RaftEntry entry() {
      return application;
    }

    @Override
    public boolean isApplicationEntry() {
      return application != null;
    }

    @Override
    public ApplicationEntry getApplicationEntry() {
      return application;
    }

    @Override
    public PersistedRaftRecord getPersistedRaftRecord() {
      throw new UnsupportedOperationException();
    }

    @Override
    public ReplicatableJournalRecord getReplicatableJournalRecord() {
      throw new UnsupportedOperationException();
    }

    @Override
    public int size() {
      return 0;
    }
  }
}
