/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import java.util.List;
import java.util.Objects;
import org.agrona.DirectBuffer;

/**
 * Decoded envelope of one Raft log entry ({@code RaftLogEntry} in {@code raft-entry-schema.xml}).
 */
public sealed interface RaftEntry {

  /** The Raft term in which this entry was appended. */
  long term();

  /**
   * Decodes one Raft entry ({@code RaftLogEntry} followed by its entry body, if any).
   *
   * <p>The buffer must hold exactly one entry; trailing bytes are only accepted for schema versions
   * newer than this reader's. Hot paths decoding many entries should reuse a {@link
   * RaftEntryReader} instead.
   *
   * @throws MalformedLogEntryException if the bytes are truncated, have trailing bytes, or do not
   *     encode a valid Raft entry
   */
  static RaftEntry readFrom(final DirectBuffer buffer) {
    return new RaftEntryReader().read(buffer);
  }

  /**
   * Opens a {@link RawLogRecordCursor} over the encoded log records carried by this entry. Only
   * application entries yield records.
   */
  default RawLogRecordCursor<RuntimeException> records() {
    return RawLogRecordScanner.EMPTY_CURSOR;
  }

  /** Role of a Raft cluster member inside a {@link Configuration} entry. */
  enum MemberType {
    INACTIVE,
    PASSIVE,
    PROMOTABLE,
    ACTIVE,
    /** A member type value introduced by a newer schema version. */
    UNKNOWN
  }

  /**
   * One Raft cluster member recorded in a {@link Configuration} entry.
   *
   * @param type the member's Raft role
   * @param updated timestamp in epoch milliseconds when the member was last updated
   * @param memberId the member identifier
   * @param incarnation the life of the member that this entry refers to; 0 for entries written
   *     before schema version 5, and for the members of the initial configuration
   */
  record Member(MemberType type, long updated, String memberId, long incarnation) {

    public Member {
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(memberId, "memberId");
    }

    /** A member of incarnation 0. */
    public Member(final MemberType type, final long updated, final String memberId) {
      this(type, updated, memberId, 0L);
    }
  }

  /**
   * A member that a {@link Configuration} entry fences: the member with this incarnation is out of
   * the partition for good.
   */
  record Fenced(String memberId, long incarnation) {

    public Fenced {
      Objects.requireNonNull(memberId, "memberId");
    }
  }

  /**
   * An application entry carrying a sequence of encoded log stream records.
   *
   * <p>{@link #applicationData()} is a zero-copy view over the input buffer.
   */
  record Application(
      long term, long lowestPosition, long highestPosition, DirectBuffer applicationData)
      implements RaftEntry {

    public Application {
      Objects.requireNonNull(applicationData, "applicationData");
    }

    @Override
    public RawLogRecordCursor<RuntimeException> records() {
      return RawLogRecord.readFrom(applicationData);
    }
  }

  /** A Raft cluster configuration entry (holds no application records). */
  record Configuration(
      long term,
      long timestamp,
      List<Member> newMembers,
      List<Member> oldMembers,
      List<Fenced> fenced,
      long membershipVersion)
      implements RaftEntry {

    public Configuration {
      newMembers = List.copyOf(newMembers);
      oldMembers = List.copyOf(oldMembers);
      fenced = List.copyOf(fenced);
    }

    /** A configuration without fenced members and with membership version 0. */
    public Configuration(
        final long term,
        final long timestamp,
        final List<Member> newMembers,
        final List<Member> oldMembers) {
      this(term, timestamp, newMembers, oldMembers, List.of(), 0L);
    }
  }

  /** A leader initial no-op entry (holds no application records). */
  record Initial(long term) implements RaftEntry {}

  /**
   * A Raft entry type introduced by a newer schema version (mirrors {@link MemberType#UNKNOWN}).
   * Its body is not decoded and its record cursor is empty.
   *
   * @param rawType the entry type value as written in the log
   * @param data a zero-copy view of the entry body after the RaftLogEntry block, possibly empty
   */
  record Unknown(long term, short rawType, DirectBuffer data) implements RaftEntry {

    public Unknown {
      Objects.requireNonNull(data, "data");
    }
  }
}
