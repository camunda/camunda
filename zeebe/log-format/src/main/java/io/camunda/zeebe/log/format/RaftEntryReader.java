/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

import io.atomix.raft.storage.serializer.ApplicationEntryDecoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder.FencedDecoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder.NewMembersDecoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder.OldMembersDecoder;
import io.atomix.raft.storage.serializer.EntryType;
import io.atomix.raft.storage.serializer.MemberType;
import io.atomix.raft.storage.serializer.RaftLogEntryDecoder;
import io.camunda.zeebe.journal.file.MessageHeaderDecoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Reusable reader for Raft entries ({@code RaftLogEntry} in {@code raft-entry-schema.xml}) that
 * reuses its SBE decoders across calls.
 *
 * <p>{@link #read(DirectBuffer)} returns an immutable {@link RaftEntry} that callers may retain.
 * {@link #readRecords(DirectBuffer)} is the allocation-free path for application entries: it
 * validates the entry and returns a reused cursor over its log records. Use {@link
 * RaftEntry#readFrom(DirectBuffer)} for one-shot decoding.
 *
 * <p>Instances are not thread-safe.
 */
public final class RaftEntryReader {

  private static final DirectBuffer EMPTY_BUFFER = new UnsafeBuffer(new byte[0]);
  private static final int RAFT_LOG_ENTRY_V0_BLOCK_LENGTH =
      RaftLogEntryDecoder.typeEncodingOffset() + RaftLogEntryDecoder.typeEncodingLength();
  private static final int APPLICATION_ENTRY_V0_BLOCK_LENGTH =
      ApplicationEntryDecoder.highestAsqnEncodingOffset()
          + ApplicationEntryDecoder.highestAsqnEncodingLength();
  private static final int CONFIGURATION_ENTRY_V0_BLOCK_LENGTH =
      ConfigurationEntryDecoder.timestampEncodingOffset()
          + ConfigurationEntryDecoder.timestampEncodingLength();
  // newMembers and oldMembers share the same v0 member layout: type followed by updated
  private static final int MEMBER_V0_BLOCK_LENGTH =
      NewMembersDecoder.updatedEncodingOffset() + NewMembersDecoder.updatedEncodingLength();

  // from version 5, a block that is shorter than this does not hold the incarnation or the
  // membership version, and a decoder would read the bytes after the block
  private static final int CONFIGURATION_ENTRY_V5_BLOCK_LENGTH =
      ConfigurationEntryDecoder.membershipVersionEncodingOffset()
          + ConfigurationEntryDecoder.membershipVersionEncodingLength();
  private static final int MEMBER_V5_BLOCK_LENGTH =
      NewMembersDecoder.incarnationEncodingOffset() + NewMembersDecoder.incarnationEncodingLength();
  private static final int FENCED_V5_BLOCK_LENGTH =
      FencedDecoder.incarnationEncodingOffset() + FencedDecoder.incarnationEncodingLength();

  private final MessageHeaderDecoder header = new MessageHeaderDecoder();
  private final RaftLogEntryDecoder raftLogEntry = new RaftLogEntryDecoder();
  private final ApplicationEntryDecoder applicationEntry = new ApplicationEntryDecoder();
  private ConfigurationEntryDecoder configurationEntry = new ConfigurationEntryDecoder();
  private final UnsafeBuffer applicationData = new UnsafeBuffer();
  private boolean configurationEntryUsed;
  private final RawLogRecordScanner.BufferCursor records = new RawLogRecordScanner.BufferCursor();

  /**
   * Detaches this reader from the last decoded buffer so it no longer references the caller's
   * memory. The reader stays reusable; a cursor returned by {@link #readRecords(DirectBuffer)} is
   * emptied.
   */
  public void reset() {
    header.wrap(EMPTY_BUFFER, 0);
    raftLogEntry.wrap(EMPTY_BUFFER, 0, 0, 0);
    applicationEntry.wrap(EMPTY_BUFFER, 0, 0, 0);
    applicationData.wrap(EMPTY_BUFFER);
    records.reset();
    // the generated member group decoders keep the buffer and cannot be re-wrapped to an empty one
    if (configurationEntryUsed) {
      configurationEntry = new ConfigurationEntryDecoder();
      configurationEntryUsed = false;
    }
  }

  /**
   * Decodes one Raft entry ({@code RaftLogEntry} followed by its entry body, if any).
   *
   * <p>The buffer must hold exactly one entry; trailing bytes are only accepted for schema versions
   * newer than this reader's. An entry type from such a newer version decodes as {@link
   * RaftEntry.Unknown}. The returned entry does not depend on this reader's state, but application
   * data and unknown entry bodies are zero-copy views over {@code buffer}.
   *
   * @throws MalformedLogEntryException if the bytes are truncated, have trailing bytes, or do not
   *     encode a valid Raft entry
   */
  public RaftEntry read(final DirectBuffer buffer) {
    try {
      return switch (readEntryKind(buffer)) {
        case APPLICATION -> {
          wrapApplicationEntry(buffer);
          yield new RaftEntry.Application(
              raftLogEntry.term(),
              applicationEntry.lowestAsqn(),
              applicationEntry.highestAsqn(),
              new UnsafeBuffer(applicationData));
        }
        case CONFIGURATION -> readConfigurationEntry(buffer);
        case INITIAL -> {
          requireInitialEntryEnd(buffer);
          yield new RaftEntry.Initial(raftLogEntry.term());
        }
        case UNKNOWN -> {
          final int offset = raftLogEntry.limit();
          yield new RaftEntry.Unknown(
              raftLogEntry.term(),
              raftLogEntry.typeRaw(),
              new UnsafeBuffer(buffer, offset, buffer.capacity() - offset));
        }
      };
    } catch (final IndexOutOfBoundsException e) {
      throw new MalformedLogEntryException("Truncated Raft entry", e);
    }
  }

  /**
   * Validates one Raft entry like {@link #read(DirectBuffer)} and returns a cursor over its log
   * records, without allocating for application entries. Configuration and initial entries return
   * an empty cursor, as do entry types from a newer schema version.
   *
   * <p>The returned cursor and its records are reused: they are valid only until the next call to
   * this method.
   *
   * @throws MalformedLogEntryException if the bytes are truncated, have trailing bytes, or do not
   *     encode a valid Raft entry
   */
  public RawLogRecordCursor<RuntimeException> readRecords(final DirectBuffer buffer) {
    try {
      return switch (readEntryKind(buffer)) {
        case APPLICATION -> {
          wrapApplicationEntry(buffer);
          yield records.wrap(applicationData);
        }
        case CONFIGURATION -> {
          readConfigurationEntry(buffer);
          yield RawLogRecordScanner.EMPTY_CURSOR;
        }
        case INITIAL -> {
          requireInitialEntryEnd(buffer);
          yield RawLogRecordScanner.EMPTY_CURSOR;
        }
        case UNKNOWN -> RawLogRecordScanner.EMPTY_CURSOR;
      };
    } catch (final IndexOutOfBoundsException e) {
      throw new MalformedLogEntryException("Truncated Raft entry", e);
    }
  }

  private EntryKind readEntryKind(final DirectBuffer buffer) {
    Objects.requireNonNull(buffer, "buffer");
    SbeUtil.wrapSafely(
        buffer, 0, header, raftLogEntry, RAFT_LOG_ENTRY_V0_BLOCK_LENGTH, "Raft entry");
    return switch (raftLogEntry.type()) {
      case ApplicationEntry -> EntryKind.APPLICATION;
      case ConfigurationEntry -> EntryKind.CONFIGURATION;
      case InitialEntry -> EntryKind.INITIAL;
      // only a newer schema version may introduce entry types this reader does not know
      case SBE_UNKNOWN -> {
        if (raftLogEntry.actingVersion() > RaftLogEntryDecoder.SCHEMA_VERSION) {
          yield EntryKind.UNKNOWN;
        }
        throw invalidEntryType();
      }
      case NULL_VAL -> throw invalidEntryType();
    };
  }

  private MalformedLogEntryException invalidEntryType() {
    return new MalformedLogEntryException(
        "Expected a Raft entry of type %d, %d or %d, but got type %d"
            .formatted(
                EntryType.ApplicationEntry.value(),
                EntryType.ConfigurationEntry.value(),
                EntryType.InitialEntry.value(),
                raftLogEntry.typeRaw()));
  }

  private void requireInitialEntryEnd(final DirectBuffer buffer) {
    SbeUtil.requireDecodedEnd(
        buffer,
        raftLogEntry.limit(),
        raftLogEntry.actingVersion(),
        RaftLogEntryDecoder.SCHEMA_VERSION,
        "initial entry");
  }

  private void wrapApplicationEntry(final DirectBuffer buffer) {
    SbeUtil.wrapSafely(
        buffer,
        raftLogEntry.limit(),
        header,
        applicationEntry,
        APPLICATION_ENTRY_V0_BLOCK_LENGTH,
        "application entry");
    SbeUtil.requireVarData(
        buffer,
        applicationEntry.limit(),
        ApplicationEntryDecoder.applicationDataHeaderLength(),
        "application entry's data");
    applicationEntry.wrapApplicationData(applicationData);
    SbeUtil.requireDecodedEnd(
        buffer,
        applicationEntry.limit(),
        applicationEntry.actingVersion(),
        ApplicationEntryDecoder.SCHEMA_VERSION,
        "application entry");
  }

  private RaftEntry.Configuration readConfigurationEntry(final DirectBuffer buffer) {
    configurationEntryUsed = true;
    final long term = raftLogEntry.term();
    final var configEntry =
        SbeUtil.wrapSafely(
            buffer,
            raftLogEntry.limit(),
            header,
            configurationEntry,
            CONFIGURATION_ENTRY_V0_BLOCK_LENGTH,
            "configuration entry");
    final int actingVersion = configEntry.actingVersion();
    if (actingVersion >= ConfigurationEntryDecoder.membershipVersionSinceVersion()
        && header.blockLength() < CONFIGURATION_ENTRY_V5_BLOCK_LENGTH) {
      throw new MalformedLogEntryException(
          "Expected a configuration entry (version %d) block of at least %d bytes, but got %d bytes"
              .formatted(actingVersion, CONFIGURATION_ENTRY_V5_BLOCK_LENGTH, header.blockLength()));
    }
    final long timestamp = configEntry.timestamp();

    SbeUtil.requireBounds(
        buffer,
        configEntry.limit(),
        NewMembersDecoder.sbeHeaderSize(),
        "configuration entry's newMembers header");
    final var newMembersDecoder = configEntry.newMembers();
    final var newMembers = new ArrayList<RaftEntry.Member>(newMembersDecoder.count());
    for (final var member : newMembersDecoder) {
      SbeUtil.requireBounds(
          buffer,
          configEntry.limit() - member.actingBlockLength(),
          member.actingBlockLength(),
          "configuration entry's newMembers entry");
      requireMemberBlock(member.actingBlockLength(), "newMembers", actingVersion);
      final var type = decodeMemberType(member.type(), member.typeRaw(), actingVersion);
      final long updated = member.updated();
      final long incarnation =
          zeroBefore(
              member.incarnation(), actingVersion, NewMembersDecoder.incarnationSinceVersion());
      SbeUtil.requireVarData(
          buffer,
          configEntry.limit(),
          NewMembersDecoder.memberIdHeaderLength(),
          "configuration entry's newMembers memberId");
      newMembers.add(new RaftEntry.Member(type, updated, member.memberId(), incarnation));
    }

    final List<RaftEntry.Member> oldMembers;
    if (actingVersion >= ConfigurationEntryDecoder.oldMembersDecoderSinceVersion()) {
      SbeUtil.requireBounds(
          buffer,
          configEntry.limit(),
          OldMembersDecoder.sbeHeaderSize(),
          "configuration entry's oldMembers header");
      final var oldMembersDecoder = configEntry.oldMembers();
      final var list = new ArrayList<RaftEntry.Member>(oldMembersDecoder.count());
      for (final var member : oldMembersDecoder) {
        SbeUtil.requireBounds(
            buffer,
            configEntry.limit() - member.actingBlockLength(),
            member.actingBlockLength(),
            "configuration entry's oldMembers entry");
        requireMemberBlock(member.actingBlockLength(), "oldMembers", actingVersion);
        final var type = decodeMemberType(member.type(), member.typeRaw(), actingVersion);
        final long updated = member.updated();
        final long incarnation =
            zeroBefore(
                member.incarnation(), actingVersion, OldMembersDecoder.incarnationSinceVersion());
        SbeUtil.requireVarData(
            buffer,
            configEntry.limit(),
            OldMembersDecoder.memberIdHeaderLength(),
            "configuration entry's oldMembers memberId");
        list.add(new RaftEntry.Member(type, updated, member.memberId(), incarnation));
      }
      oldMembers = list;
    } else {
      oldMembers = List.of();
    }

    final List<RaftEntry.Fenced> fenced;
    if (actingVersion >= ConfigurationEntryDecoder.fencedDecoderSinceVersion()) {
      SbeUtil.requireBounds(
          buffer,
          configEntry.limit(),
          FencedDecoder.sbeHeaderSize(),
          "configuration entry's fenced header");
      final var fencedDecoder = configEntry.fenced();
      final var list = new ArrayList<RaftEntry.Fenced>(fencedDecoder.count());
      for (final var entry : fencedDecoder) {
        SbeUtil.requireBounds(
            buffer,
            configEntry.limit() - entry.actingBlockLength(),
            entry.actingBlockLength(),
            "configuration entry's fenced entry");
        requireFencedBlock(entry.actingBlockLength());
        final long incarnation = entry.incarnation();
        SbeUtil.requireVarData(
            buffer,
            configEntry.limit(),
            FencedDecoder.memberIdHeaderLength(),
            "configuration entry's fenced memberId");
        list.add(new RaftEntry.Fenced(entry.memberId(), incarnation));
      }
      fenced = list;
    } else {
      fenced = List.of();
    }
    final long membershipVersion =
        zeroBefore(
            configEntry.membershipVersion(),
            actingVersion,
            ConfigurationEntryDecoder.membershipVersionSinceVersion());
    SbeUtil.requireDecodedEnd(
        buffer,
        configEntry.limit(),
        actingVersion,
        ConfigurationEntryDecoder.SCHEMA_VERSION,
        "configuration entry");
    return new RaftEntry.Configuration(
        term, timestamp, newMembers, oldMembers, fenced, membershipVersion);
  }

  /**
   * A field that a version of the schema before its {@code sinceVersion} did not write is 0. The
   * version decides, not the null value of the field: that is a valid value in a newer entry.
   */
  private static long zeroBefore(
      final long value, final int actingVersion, final int sinceVersion) {
    return actingVersion < sinceVersion ? 0L : value;
  }

  private static void requireFencedBlock(final int blockLength) {
    if (blockLength < FENCED_V5_BLOCK_LENGTH) {
      throw new MalformedLogEntryException(
          "Expected configuration entry's fenced entries of at least %d bytes, but got %d bytes"
              .formatted(FENCED_V5_BLOCK_LENGTH, blockLength));
    }
  }

  private static void requireMemberBlock(
      final int blockLength, final String group, final int actingVersion) {
    final int minimum =
        actingVersion >= ConfigurationEntryDecoder.membershipVersionSinceVersion()
            ? MEMBER_V5_BLOCK_LENGTH
            : MEMBER_V0_BLOCK_LENGTH;
    if (blockLength < minimum) {
      throw new MalformedLogEntryException(
          "Expected configuration entry's %s entries of at least %d bytes, but got %d bytes"
              .formatted(group, minimum, blockLength));
    }
  }

  private static RaftEntry.MemberType decodeMemberType(
      final MemberType type, final short rawType, final int actingVersion) {
    return switch (type) {
      case INACTIVE -> RaftEntry.MemberType.INACTIVE;
      case PASSIVE -> RaftEntry.MemberType.PASSIVE;
      case PROMOTABLE -> RaftEntry.MemberType.PROMOTABLE;
      case ACTIVE -> RaftEntry.MemberType.ACTIVE;
      // only a newer schema version may introduce member types this reader does not know
      case SBE_UNKNOWN -> {
        if (actingVersion > ConfigurationEntryDecoder.SCHEMA_VERSION) {
          yield RaftEntry.MemberType.UNKNOWN;
        }
        throw invalidMemberType(rawType, actingVersion);
      }
      case NULL_VAL -> throw invalidMemberType(rawType, actingVersion);
    };
  }

  private static MalformedLogEntryException invalidMemberType(
      final short rawType, final int actingVersion) {
    return new MalformedLogEntryException(
        "Expected a valid configuration member type for version %d, but got %d"
            .formatted(actingVersion, rawType));
  }

  private enum EntryKind {
    APPLICATION,
    CONFIGURATION,
    INITIAL,
    UNKNOWN
  }
}
