/*
 * Copyright 2015-present Open Networking Foundation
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
package io.atomix.raft.cluster.impl;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.log.RaftLogReader;
import io.camunda.zeebe.journal.CorruptedJournalException;
import io.camunda.zeebe.journal.CorruptedJournalException.MissingRecord;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotChunkReader;
import java.nio.ByteBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Cluster member state. */
public final class RaftMemberContext {

  private static final Logger LOG = LoggerFactory.getLogger(RaftMemberContext.class);

  private final DefaultRaftMember member;
  private final int maxAppendsPerMember;
  private boolean open = true;
  private long term;
  private long configIndex;
  private long snapshotIndex;
  private long nextSnapshotIndex;
  private ByteBuffer nextSnapshotChunk;
  private long matchIndex;
  private long heartbeatTime;
  private long responseTime;
  private int inFlightAppendCount;
  private boolean appendSucceeded;
  private boolean configuring;
  private boolean installing;
  private int failures;
  private long failureTime;
  private volatile RaftLogReader reader;
  private RaftLog raftLog;
  // A reset is also called while handling a response, where a failure only completes a future.
  // Kept to fail the next read for the member, which the heartbeat does on the Raft thread.
  private CorruptedJournalException readerFailure;
  // a PASSIVE member's reader reads only up to the commit index
  private boolean readsCommittedOnly;
  private SnapshotChunkReader snapshotChunkReader;
  private IndexedRaftLogEntry currentEntry;
  // the index of the next entry to send, also when there is no current entry because the log
  // starts after the previous entry
  private long nextIndex;
  // the index of the entry the reader reads next, which is before the next index when a reset
  // stops early, e.g. at an entry that a committed reader may not read yet
  private long readerIndex;

  // Number of bytes remaining to replicate for this member for any pending/in-flight snapshot
  // install
  private long snapshotReplicationLag;
  // Size in bytes of any in-flight snapshot chunk being sent to this member
  private long snapshotChunkBytesInFlight;

  // Number of bytes remaining to replicate to this member for log appends
  private long logReplicationLag;
  // Cumulative number of bytes assigned to append requests across the lifetime of this instance.
  // The watermark is only incremented, never decreased or reset. For each append request, we track
  // the value of the watermark after incrementing it for that request. When the append request is
  // successfully acknowledged, we check that no later append request has yet been acknowledged by
  // comparing the tracked watermark to acknowledgedAppendWatermark. If the acknowledged watermark
  // is less than the watermark for the request, we can calculate the number of bytes replicated
  // since the last acknowledgement by subtracting the request watermark from the acknowledged one.
  // If it's greater than or equal to the acknowledged watermark, we know that a later append
  // request has already been acknowledged (and that the earlier log entries have already been
  // replicated).
  private long sentAppendWatermark;
  private long acknowledgedAppendWatermark;

  RaftMemberContext(
      final DefaultRaftMember member,
      final RaftClusterContext cluster,
      final int maxAppendsPerMember) {
    this.member = checkNotNull(member, "member cannot be null").setCluster(cluster);
    this.maxAppendsPerMember = maxAppendsPerMember;
  }

  /** Resets the member state. */
  public void resetState(final RaftLog log) {
    snapshotIndex = 0;
    nextSnapshotIndex = 0;
    nextSnapshotChunk = null;
    matchIndex = 0;
    heartbeatTime = 0;
    responseTime = 0;
    inFlightAppendCount = 0;
    configuring = false;
    installing = false;
    appendSucceeded = false;
    failures = 0;
    failureTime = 0;
    snapshotReplicationLag = 0;
    snapshotChunkBytesInFlight = 0;
    logReplicationLag = 0;
    acknowledgedAppendWatermark = sentAppendWatermark;

    if (reader != null) {
      closeReader();
      openReader(log);
    }
  }

  public void close() {
    open = false;
    member.close();
    closeReader();
    if (snapshotChunkReader != null) {
      snapshotChunkReader.close();
      snapshotChunkReader = null;
    }
  }

  public boolean isOpen() {
    return open;
  }

  private void closeReader() {
    if (reader != null) {
      reader.close();
      reader = null;
    }
  }

  public boolean hasReplicationContext() {
    return reader != null;
  }

  public void openReplicationContext(final RaftLog log) {
    if (!open) {
      throw new IllegalStateException("Member context already closed");
    }
    resetState(log);
    openReader(log);
  }

  public void closeReplicationContext() {
    closeReader();
  }

  private void openReader(final RaftLog log) {
    raftLog = log;
    readerFailure = null;
    readsCommittedOnly = member.getType() == RaftMember.Type.PASSIVE;
    reader = newReader(log);
    if (reader != null) {
      resetReaderAtEndOfLog(reader);
    }
  }

  private RaftLogReader newReader(final RaftLog log) {
    return switch (member.getType()) {
      case PASSIVE -> log.openCommittedReader();
      case PROMOTABLE, ACTIVE -> log.openUncommittedReader();
      case INACTIVE -> {
        LoggerFactory.getLogger(RaftMemberContext.class)
            .error("Cannot open log reader for inactive member");
        yield null;
      }
    };
  }

  private void resetReaderAtEndOfLog(final RaftLogReader reader) {
    try {
      reader.seekToLast();
    } catch (final MissingRecord e) {
      failIfEntryIsMissing(e.index());
      // the entry is there after all: the log was compacted or reset while the reader walked it
      reader.seekToLast();
    }
    if (reader.hasNext()) {
      currentEntry = reader.next();
      nextIndex = currentEntry.index() + 1;
    } else {
      currentEntry = null;
      nextIndex = 0;
    }
    readerIndex = nextIndex;
  }

  /**
   * Returns a boolean indicating whether an append request can be sent to the member.
   *
   * @return Indicates whether an append request can be sent to the member.
   */
  public boolean canAppend() {
    return open
        && (inFlightAppendCount == 0
            || (appendSucceeded && inFlightAppendCount < maxAppendsPerMember));
  }

  /**
   * Returns whether a heartbeat can be sent to the member.
   *
   * @return Indicates whether a heartbeat can be sent to the member.
   */
  public boolean canHeartbeat() {
    return open && inFlightAppendCount == 0;
  }

  /** Flags the last append to the member as successful. */
  public void appendSucceeded() {
    appendSucceeded(true);
  }

  /** Whether an append has been successfully replicated to this member during this term. */
  public boolean hasAckedAppend() {
    return appendSucceeded;
  }

  /**
   * Sets whether the last append to the member succeeded.
   *
   * @param succeeded Whether the last append to the member succeeded.
   */
  private void appendSucceeded(final boolean succeeded) {
    appendSucceeded = succeeded;
  }

  /** Flags the last append to the member is failed. */
  public void appendFailed() {
    appendSucceeded(false);
  }

  /** Starts an append request to the member. */
  public void startAppend() {
    inFlightAppendCount++;
  }

  /** Completes an append request to the member. */
  public void completeAppend() {
    // Floor at zero: resetState() zeroes the in-flight count - necessarily so, because it must
    // recover slots stranded by a previous leader's closed appender, whose response callbacks
    // never run - but responses to appends started before a reset within the same leadership
    // still arrive here. For example, a member's type change (such as a promotion) resets its
    // state while heartbeats to it are in flight. Without the floor, such a response makes the
    // count negative, and canAppend()/canHeartbeat() - both testing for == 0 - may never hold
    // again, permanently silencing the leader towards this member. With the floor, the worst
    // case is a transiently over-permissive count, i.e. one extra concurrent append.
    inFlightAppendCount = Math.max(0, inFlightAppendCount - 1);
  }

  /**
   * Returns a boolean indicating whether a configure request can be sent to the member.
   *
   * @return Indicates whether a configure request can be sent to the member.
   */
  public boolean canConfigure() {
    return open && !configuring;
  }

  /** Starts a configure request to the member. */
  public void startConfigure() {
    configuring = true;
  }

  /** Completes a configure request to the member. */
  public void completeConfigure() {
    configuring = false;
  }

  /**
   * Returns a boolean indicating whether an install request can be sent to the member.
   *
   * @return Indicates whether an install request can be sent to the member.
   */
  public boolean canInstall() {
    return open && !installing;
  }

  /** Starts an install request to the member. */
  public void startInstall() {
    installing = true;
  }

  /** Completes an install request to the member. */
  public void completeInstall() {
    installing = false;
  }

  /**
   * Increments the member failure count.
   *
   * @return The member state.
   */
  public int incrementFailureCount() {
    if (failures++ == 0) {
      failureTime = System.currentTimeMillis();
    }
    return failures;
  }

  /** Resets the member failure count. */
  public void resetFailureCount() {
    failures = 0;
    failureTime = 0;
  }

  @Override
  public String toString() {
    return toStringHelper(this)
        .add("member", member.memberId())
        .add("term", term)
        .add("configIndex", configIndex)
        .add("snapshotIndex", snapshotIndex)
        .add("nextSnapshotIndex", nextSnapshotIndex)
        .add("nextSnapshotChunk", nextSnapshotChunk)
        .add("matchIndex", matchIndex)
        .add("heartbeatTime", heartbeatTime)
        .add("appending", inFlightAppendCount)
        .add("appendSucceeded", appendSucceeded)
        .add("configuring", configuring)
        .add("installing", installing)
        .add("failures", failures)
        .add("snapshotReplicationLag", snapshotReplicationLag)
        .add("logReplicationLag", logReplicationLag)
        .toString();
  }

  /**
   * Returns the member configuration index.
   *
   * @return The member configuration index.
   */
  public long getConfigIndex() {
    return configIndex;
  }

  /**
   * Sets the member configuration index.
   *
   * @param configIndex The member configuration index.
   */
  public void setConfigIndex(final long configIndex) {
    this.configIndex = configIndex;
  }

  /**
   * Returns the member term.
   *
   * @return The member term.
   */
  public long getConfigTerm() {
    return term;
  }

  /**
   * Sets the member term.
   *
   * @param term The member term.
   */
  public void setConfigTerm(final long term) {
    this.term = term;
  }

  /**
   * Returns the member failure count.
   *
   * @return The member failure count.
   */
  public int getFailureCount() {
    return failures;
  }

  /**
   * Returns the member failure time.
   *
   * @return the member failure time
   */
  public long getFailureTime() {
    return failureTime;
  }

  /**
   * Returns the member heartbeat time.
   *
   * @return The member heartbeat time.
   */
  public long getHeartbeatTime() {
    return heartbeatTime;
  }

  /**
   * Sets the member heartbeat time.
   *
   * @param heartbeatTime The member heartbeat time.
   */
  public void setHeartbeatTime(final long heartbeatTime) {
    this.heartbeatTime = Math.max(this.heartbeatTime, heartbeatTime);
  }

  /**
   * Returns the member's match index.
   *
   * @return The member's match index.
   */
  public long getMatchIndex() {
    return matchIndex;
  }

  /**
   * Sets the member's match index.
   *
   * @param matchIndex The member's match index.
   */
  public void setMatchIndex(final long matchIndex) {
    checkArgument(matchIndex >= 0, "matchIndex must be positive");
    this.matchIndex = matchIndex;
  }

  /**
   * Returns the member.
   *
   * @return The member.
   */
  public DefaultRaftMember getMember() {
    return member;
  }

  /** Returns true if this context is for the incarnation that the given member has. */
  public boolean matchesIncarnation(final RaftMember other) {
    return member.incarnation() == other.incarnation();
  }

  /**
   * Returns the member's next snapshot index.
   *
   * @return The member's next snapshot index.
   */
  public long getNextSnapshotIndex() {
    return nextSnapshotIndex;
  }

  /**
   * Sets the member's next snapshot index.
   *
   * @param nextSnapshotIndex The member's next snapshot index.
   */
  public void setNextSnapshotIndex(final long nextSnapshotIndex) {
    this.nextSnapshotIndex = nextSnapshotIndex;
  }

  /**
   * Returns the member's next expected snapshot chunk ID.
   *
   * @return The member's next expected chunk ID.
   */
  public ByteBuffer getNextSnapshotChunk() {
    return nextSnapshotChunk;
  }

  /**
   * Sets the member's next expected snapshot chunk ID.
   *
   * @param nextSnapshotChunk The member's next expected snapshot chunk ID.
   */
  public void setNextSnapshotChunkId(final ByteBuffer nextSnapshotChunk) {
    this.nextSnapshotChunk = nextSnapshotChunk;
  }

  /**
   * Returns the member response time.
   *
   * @return The member response time.
   */
  public long getResponseTime() {
    return responseTime;
  }

  /**
   * Sets the member response time.
   *
   * @param responseTime The member response time.
   */
  public void setResponseTime(final long responseTime) {
    this.responseTime = Math.max(this.responseTime, responseTime);
  }

  /**
   * Returns the member's current snapshot index.
   *
   * @return The member's current snapshot index.
   */
  public long getSnapshotIndex() {
    return snapshotIndex;
  }

  /**
   * Sets the member's current snapshot index.
   *
   * @param snapshotIndex The member's current snapshot index.
   */
  public void setSnapshotIndex(final long snapshotIndex) {
    this.snapshotIndex = snapshotIndex;
  }

  public SnapshotChunkReader getSnapshotChunkReader() {
    return snapshotChunkReader;
  }

  public void setSnapshotChunkReader(final SnapshotChunkReader snapshotChunkReader) {
    this.snapshotChunkReader = snapshotChunkReader;
  }

  /** Decrements the snapshot replication lag by {@code bytes}, floored at 0. */
  public void subtractSnapshotReplicationLag(final long bytes) {
    snapshotReplicationLag = Math.max(0, snapshotReplicationLag - bytes);
  }

  /**
   * Returns the number of bytes remaining to replicate for this member for any pending/in-flight
   * snapshot installs
   *
   * @return The snapshot replication lag, in bytes.
   */
  public long getSnapshotReplicationLag() {
    return snapshotReplicationLag;
  }

  /**
   * Sets the remaining snapshot bytes this follower still needs when a snapshot install begins.
   * Decremented per acknowledged chunk and zeroed on completion.
   *
   * @param snapshotReplicationLag the snapshot's total size in bytes
   */
  public void setSnapshotReplicationLag(final long snapshotReplicationLag) {
    checkArgument(snapshotReplicationLag >= 0, "snapshotReplicationLag must be positive");
    this.snapshotReplicationLag = snapshotReplicationLag;
  }

  /**
   * Returns the size in bytes of any in-flight snapshot chunk being sent to this member.
   *
   * @return The size of any in-flight snapshot chunk, in bytes.
   */
  public long getSnapshotChunkBytesInFlight() {
    return snapshotChunkBytesInFlight;
  }

  /**
   * Sets the raw content size of the snapshot chunk currently being sent, so it can be subtracted
   * from the snapshot replication lag when the chunk is acknowledged.
   *
   * @param snapshotChunkBytesInFlight the raw content size of the in-flight chunk
   */
  public void setSnapshotChunkBytesInFlight(final long snapshotChunkBytesInFlight) {
    this.snapshotChunkBytesInFlight = snapshotChunkBytesInFlight;
  }

  /** Tracks replication lag for each locally-appended entry. */
  public void recordAppendedBytes(final long appendedBytes) {
    logReplicationLag += appendedBytes;
  }

  /**
   * Update the watermark tracking appended bytes for lag replication, and return the new watermark.
   *
   * @param bytes the size of this append batch, in bytes
   * @return the updated watermark
   */
  public long recordInFlightAppend(final long bytes) {
    sentAppendWatermark += bytes;
    return sentAppendWatermark;
  }

  /**
   * Acknowledges every byte up to {@code appendWatermark}. A later successful request therefore
   * accounts for an earlier request whose local future timed out, while callbacks at or below the
   * current watermark are no-ops.
   */
  public void acknowledgeInFlightAppends(final long appendWatermark) {
    if (appendWatermark <= acknowledgedAppendWatermark) {
      return;
    }
    final long acknowledgedBytes = appendWatermark - acknowledgedAppendWatermark;
    if (acknowledgedBytes > logReplicationLag) {
      LOG.warn(
          "Log replication lag underflow for member {}: lag={}, acknowledged bytes={}, "
              + "append watermark={}, previous watermark={}",
          member.memberId(),
          logReplicationLag,
          acknowledgedBytes,
          appendWatermark,
          acknowledgedAppendWatermark);
      logReplicationLag = 0;
    } else {
      logReplicationLag -= acknowledgedBytes;
    }
    acknowledgedAppendWatermark = appendWatermark;
  }

  /**
   * Returns the number of bytes remaining to replicate to this member for log appends.
   *
   * @return The log replication lag, in bytes.
   */
  public long getLogReplicationLag() {
    return logReplicationLag;
  }

  /**
   * The total per-follower replication lag in bytes.
   *
   * <p>This is the outstanding log replication bytes plus the remaining snapshot-install bytes.
   *
   * @return the replication lag in bytes, never negative
   */
  public long getReplicationLagBytes() {
    return Math.max(0, logReplicationLag + snapshotReplicationLag);
  }

  /**
   * @throws io.camunda.zeebe.journal.CorruptedJournalException when the log holds the next entry,
   *     but cannot return it
   */
  public boolean hasNextEntry() {
    if (readerFailure != null) {
      throw readerFailure;
    }

    if (reader.hasNext()) {
      return true;
    }

    // legitimate ends: the end of the log, or of what a committed reader may read, compacted
    // entries, and a log reset for a snapshot
    if ((readsCommittedOnly && readerIndex > raftLog.getCommitIndex())
        || readerIndex < raftLog.getFirstIndex()
        || readerIndex > raftLog.getLastIndex()) {
      return false;
    }

    failIfEntryIsMissing(readerIndex);

    // the entry is there: the reader's segment was compacted, and it only moves on after a seek
    readerIndex = reader.seek(readerIndex);
    return reader.hasNext();
  }

  public IndexedRaftLogEntry nextEntry() {
    currentEntry = reader.next();
    nextIndex = currentEntry.index() + 1;
    readerIndex = nextIndex;
    return currentEntry;
  }

  public IndexedRaftLogEntry getCurrentEntry() {
    return currentEntry;
  }

  public long getCurrentIndex() {
    return currentEntry != null ? currentEntry.index() : 0;
  }

  public long getNextIndex() {
    return nextIndex;
  }

  public void reset(final long index) {
    // set nextIndex explicitly so that it is visible even if currentEntry is null (e.g. if the log
    // starts after the previous entry)
    nextIndex = index;
    try {
      currentEntry = seekToEntry(index - 1);
      readerFailure = null;
    } catch (final CorruptedJournalException e) {
      readerFailure = e;
      throw e;
    }

    resetLogReplicationLag(reader);
  }

  /**
   * Returns the entry at the index and leaves the reader after it, or returns null if the log has
   * no such entry.
   *
   * @throws CorruptedJournalException when the reader stops at an entry that is missing
   */
  private IndexedRaftLogEntry seekToEntry(final long index) {
    try {
      readerIndex = reader.seek(index);
    } catch (final MissingRecord e) {
      readerIndex = e.index();
      failIfEntryIsMissing(readerIndex);
      // the entry is there after all: the log was compacted or reset while the reader walked it
      return null;
    }

    // a PASSIVE member's committed reader stops at a missing entry without failing
    if (readerIndex <= index && !reader.hasNext()) {
      failIfEntryIsMissing(readerIndex);
    }
    if (readerIndex != index || !reader.hasNext()) {
      return null;
    }
    readerIndex = index + 1;
    return reader.next();
  }

  /**
   * A PASSIVE member's committed reader ends at the commit index; an entry after it is not missing
   * yet. Every other reader reads the whole log, where any entry it cannot read is missing.
   */
  private void failIfEntryIsMissing(final long index) {
    if (readsCommittedOnly) {
      raftLog.failIfCommittedEntryIsMissing(index);
    } else {
      raftLog.failIfEntryIsMissing(index);
    }
  }

  public void beginSnapshotInstall(final RaftLog log, final PersistedSnapshot persistedSnapshot) {
    setNextSnapshotIndex(persistedSnapshot.getIndex());
    setNextSnapshotChunkId(null);
    setSnapshotReplicationLag(persistedSnapshot.getTotalSizeInBytes());

    // Get the remaining log bytes after the snapshot with a temporary reader to avoid disrupting
    // the current reader
    try (final var lagReader = newReader(log)) {
      if (lagReader == null) {
        return;
      }
      lagReader.seek(persistedSnapshot.getIndex() + 1);
      resetLogReplicationLag(lagReader);
    }
  }

  private void resetLogReplicationLag(final RaftLogReader lagReader) {
    // Advance the acknowledged watermark to the sent watermark to invalidate callbacks for every
    // request issued before the reset, and recalculate the lag from the follower's new replication
    // position.
    acknowledgedAppendWatermark = sentAppendWatermark;
    logReplicationLag = lagReader.bytesUntilEnd();
  }
}
