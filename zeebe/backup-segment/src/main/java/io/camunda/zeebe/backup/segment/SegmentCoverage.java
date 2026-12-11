/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.log.format.RaftEntryReader;
import io.camunda.zeebe.log.format.RawLogRecord;
import java.util.Optional;
import java.util.OptionalLong;
import org.agrona.DirectBuffer;

/**
 * Journal index and record position bounds covered by a segment while it is written.
 *
 * <p>Each entry is first checked by {@link #validate(long, DirectBuffer)}, which only records its
 * bounds as pending, and then {@link #commit() committed} once it has been written, so an entry
 * whose write fails never extends the coverage reported in the footer. Validation reuses one {@link
 * RaftEntryReader} and allocates nothing per entry. Instances are not thread-safe.
 */
final class SegmentCoverage {

  private final RaftEntryReader raftEntryReader = new RaftEntryReader();
  private final PositionOrder positionOrder;

  private long firstIndex = -1;
  private long lastIndex = -1;
  private long firstPosition = -1;
  private long lastPosition = -1;
  private long latestTimestamp;

  private long pendingIndex = -1;
  private boolean pendingHasRecords;
  private long pendingFirstPos;
  private long pendingLastPos;
  private long pendingMaxTs;

  SegmentCoverage(final PositionOrder positionOrder) {
    this.positionOrder = positionOrder;
  }

  boolean isEmpty() {
    return firstIndex < 0;
  }

  /**
   * Validates that the entry at {@code index} directly follows the last committed entry and that
   * the records in its Raft entry {@code data} have non-negative positions following the {@link
   * PositionOrder}, both within the entry and after the last record of all committed entries.
   * Entries without records do not interrupt the order. Records the entry's bounds as pending,
   * replacing any previously validated but uncommitted entry.
   *
   * @throws IllegalArgumentException if the index or a position breaks these rules
   * @throws io.camunda.zeebe.log.format.MalformedLogEntryException if {@code data} is not a valid
   *     Raft entry
   */
  void validate(final long index, final DirectBuffer data) {
    pendingIndex = -1;
    if (lastIndex >= 0 && index != lastIndex + 1) {
      throw new IllegalArgumentException(
          "Expected index %d, but got %d".formatted(lastIndex + 1, index));
    }
    boolean hasRecords = false;
    long firstPos = -1;
    long previousPos = lastPosition;
    long maxTs = Long.MIN_VALUE;
    final var records = raftEntryReader.readRecords(data);
    for (RawLogRecord record; (record = records.next()) != null; ) {
      final long pos = record.position();
      if (pos < 0) {
        throw new IllegalArgumentException(
            "Expected a non-negative record position at index %d, but got %d"
                .formatted(index, pos));
      }
      if (previousPos >= 0 && !positionOrder.allows(previousPos, pos)) {
        throw new IllegalArgumentException(
            "Expected %s record positions at index %d, but got %d after %d"
                .formatted(positionOrder.description, index, pos, previousPos));
      }
      if (!hasRecords) {
        firstPos = pos;
        hasRecords = true;
      }
      maxTs = Math.max(maxTs, record.timestamp());
      previousPos = pos;
    }
    pendingIndex = index;
    pendingHasRecords = hasRecords;
    pendingFirstPos = firstPos;
    pendingLastPos = previousPos;
    pendingMaxTs = maxTs;
  }

  /** Detaches the cached {@link RaftEntryReader} from the last validated entry's buffer. */
  void reset() {
    raftEntryReader.reset();
  }

  /** The first record position of the pending entry, or {@code -1} if it holds no records. */
  long pendingFirstPosition() {
    return pendingFirstPos;
  }

  /** The last record position of the pending entry, or {@code -1} if it holds no records. */
  long pendingLastPosition() {
    return pendingHasRecords ? pendingLastPos : -1;
  }

  /** Extends the committed bounds by the pending entry from the last successful validation. */
  void commit() {
    if (pendingIndex < 0) {
      throw new IllegalStateException("Expected a validated entry to commit, but there is none");
    }
    if (firstIndex < 0) {
      firstIndex = pendingIndex;
    }
    lastIndex = pendingIndex;
    if (pendingHasRecords) {
      latestTimestamp = firstPosition < 0 ? pendingMaxTs : Math.max(latestTimestamp, pendingMaxTs);
      if (firstPosition < 0) {
        firstPosition = pendingFirstPos;
      }
      lastPosition = pendingLastPos;
    }
    pendingIndex = -1;
  }

  IndexRange indices() {
    return new IndexRange(firstIndex, lastIndex);
  }

  Optional<PositionRange> positions() {
    return firstPosition < 0
        ? Optional.empty()
        : Optional.of(new PositionRange(firstPosition, lastPosition));
  }

  OptionalLong latestRecordTimestamp() {
    return firstPosition < 0 ? OptionalLong.empty() : OptionalLong.of(latestTimestamp);
  }

  /** How the record positions of consecutive records must relate. */
  enum PositionOrder {
    /** Each position is greater than the previous one, as the writer requires. */
    INCREASING("strictly increasing"),
    /**
     * Each position directly follows the previous one, as Raft only appends application entries
     * that continue the previous entry's positions; required when reading a backup back.
     */
    CONSECUTIVE("consecutive");

    private final String description;

    PositionOrder(final String description) {
      this.description = description;
    }

    private boolean allows(final long previous, final long next) {
      return this == CONSECUTIVE ? next == previous + 1 : next > previous;
    }
  }
}
