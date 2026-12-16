/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft.storage.serializer;

import static io.atomix.raft.storage.serializer.SerializerUtil.getSBEType;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder.FencedDecoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder.NewMembersDecoder;
import io.atomix.raft.storage.serializer.ConfigurationEntryDecoder.OldMembersDecoder;
import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RaftEntryReader;
import io.camunda.zeebe.util.SbeUtil;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

public class RaftEntrySBESerializer implements RaftEntrySerializer {
  final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
  final RaftLogEntryEncoder raftLogEntryEncoder = new RaftLogEntryEncoder();
  final ApplicationEntryEncoder applicationEntryEncoder = new ApplicationEntryEncoder();
  final ConfigurationEntryEncoder configurationEntryEncoder = new ConfigurationEntryEncoder();
  private final RaftEntryReader entryReader = new RaftEntryReader();

  @Override
  public int getApplicationEntrySerializedLength(final ApplicationEntry entry) {
    // raft frame length
    return headerEncoder.encodedLength()
        + raftLogEntryEncoder.sbeBlockLength()
        // + application entry length
        + headerEncoder.encodedLength()
        + applicationEntryEncoder.sbeBlockLength()
        + RecordDataEncoder.dataHeaderLength()
        + entry.dataWriter().getLength();
  }

  @Override
  public int getInitialEntrySerializedLength() {
    return headerEncoder.encodedLength() + raftLogEntryEncoder.sbeBlockLength();
  }

  @Override
  public int getConfigurationEntrySerializedLength(final ConfigurationEntry entry) {
    // raft frame length
    return headerEncoder.encodedLength()
        + raftLogEntryEncoder.sbeBlockLength()
        // configuration entry length
        + headerEncoder.encodedLength()
        // timestamp
        + configurationEntryEncoder.sbeBlockLength()
        // new members header
        + NewMembersDecoder.sbeHeaderSize()
        // new member entries
        + entry.newMembers().stream().mapToInt(this::getNewMemberEntryLength).sum()
        // old members header
        + OldMembersDecoder.sbeHeaderSize()
        // old member entries
        + entry.oldMembers().stream().mapToInt(this::getOldMemberEntryLength).sum()
        // fenced header
        + FencedDecoder.sbeHeaderSize()
        // fenced entries
        + entry.fenced().stream().mapToInt(this::getFencedEntryLength).sum();
  }

  @Override
  public int writeApplicationEntry(
      final long term,
      final ApplicationEntry entry,
      final MutableDirectBuffer buffer,
      final int offset) {

    final int entryOffset = writeRaftFrame(term, EntryType.ApplicationEntry, buffer, offset);

    headerEncoder
        .wrap(buffer, offset + entryOffset)
        .blockLength(applicationEntryEncoder.sbeBlockLength())
        .templateId(applicationEntryEncoder.sbeTemplateId())
        .schemaId(applicationEntryEncoder.sbeSchemaId())
        .version(applicationEntryEncoder.sbeSchemaVersion());
    applicationEntryEncoder.wrap(buffer, offset + entryOffset + headerEncoder.encodedLength());
    applicationEntryEncoder.lowestAsqn(entry.lowestPosition()).highestAsqn(entry.highestPosition());
    SbeUtil.writeNested(
        entry.dataWriter(),
        ApplicationEntryEncoder.applicationDataHeaderLength(),
        applicationEntryEncoder,
        ByteOrder.LITTLE_ENDIAN);

    return entryOffset + headerEncoder.encodedLength() + applicationEntryEncoder.encodedLength();
  }

  @Override
  public int writeInitialEntry(
      final long term,
      final InitialEntry entry,
      final MutableDirectBuffer buffer,
      final int offset) {

    return writeRaftFrame(term, EntryType.InitialEntry, buffer, offset);
  }

  @Override
  public int writeConfigurationEntry(
      final long term,
      final ConfigurationEntry entry,
      final MutableDirectBuffer buffer,
      final int offset) {
    final int entryOffset = writeRaftFrame(term, EntryType.ConfigurationEntry, buffer, offset);

    headerEncoder
        .wrap(buffer, offset + entryOffset)
        .blockLength(configurationEntryEncoder.sbeBlockLength())
        .templateId(configurationEntryEncoder.sbeTemplateId())
        .schemaId(configurationEntryEncoder.sbeSchemaId())
        .version(configurationEntryEncoder.sbeSchemaVersion());

    configurationEntryEncoder.wrap(buffer, offset + entryOffset + headerEncoder.encodedLength());

    configurationEntryEncoder
        .timestamp(entry.timestamp())
        .membershipVersion(entry.membershipVersion());

    final var newMembersEncoder =
        configurationEntryEncoder.newMembersCount(entry.newMembers().size());
    for (final RaftMember member : entry.newMembers()) {
      final var memberId = member.memberId().id();
      newMembersEncoder
          .next()
          .type(getSBEType(member.getType()))
          .updated(member.getLastUpdated().toEpochMilli())
          .incarnation(member.incarnation())
          .memberId(memberId);
    }

    final var oldMembersEncoder =
        configurationEntryEncoder.oldMembersCount(entry.oldMembers().size());
    for (final RaftMember member : entry.oldMembers()) {
      final var memberId = member.memberId().id();
      oldMembersEncoder
          .next()
          .type(getSBEType(member.getType()))
          .updated(member.getLastUpdated().toEpochMilli())
          .incarnation(member.incarnation())
          .memberId(memberId);
    }

    final var fencedEncoder = configurationEntryEncoder.fencedCount(entry.fenced().size());
    for (final FencedMember fenced : entry.fenced()) {
      fencedEncoder.next().incarnation(fenced.incarnation()).memberId(fenced.memberId().id());
    }

    return entryOffset + headerEncoder.encodedLength() + configurationEntryEncoder.encodedLength();
  }

  @Override
  public RaftLogEntry readRaftLogEntry(final DirectBuffer buffer) {
    return switch (entryReader.read(buffer)) {
      case final RaftEntry.Application app ->
          new RaftLogEntry(
              app.term(),
              new SerializedApplicationEntry(
                  app.lowestPosition(), app.highestPosition(), app.applicationData()));
      case final RaftEntry.Configuration config ->
          new RaftLogEntry(
              config.term(),
              new ConfigurationEntry(
                  config.timestamp(),
                  toRaftMembers(config.newMembers()),
                  toRaftMembers(config.oldMembers()),
                  config.fenced().stream()
                      .<FencedMember>map(
                          fenced ->
                              new FencedMember(
                                  MemberId.from(fenced.memberId()), fenced.incarnation()))
                      .toList(),
                  config.membershipVersion()));
      case final RaftEntry.Initial initial -> new RaftLogEntry(initial.term(), new InitialEntry());
      // a Raft node must not replicate or apply an entry type it cannot interpret
      case final RaftEntry.Unknown unknown ->
          throw new MalformedLogEntryException(
              "Unsupported Raft entry type %d".formatted(unknown.rawType()));
    };
  }

  private static List<RaftMember> toRaftMembers(final List<RaftEntry.Member> members) {
    return members.stream()
        .<RaftMember>map(
            member ->
                new DefaultRaftMember(
                    MemberId.from(member.memberId()),
                    toRaftMemberType(member.type()),
                    Instant.ofEpochMilli(member.updated()),
                    member.incarnation()))
        .toList();
  }

  private static RaftMember.Type toRaftMemberType(final RaftEntry.MemberType type) {
    return switch (type) {
      case INACTIVE -> RaftMember.Type.INACTIVE;
      case PASSIVE -> RaftMember.Type.PASSIVE;
      case PROMOTABLE -> RaftMember.Type.PROMOTABLE;
      case ACTIVE -> RaftMember.Type.ACTIVE;
      case UNKNOWN -> throw new IllegalStateException("Unexpected member type " + type);
    };
  }

  private int getNewMemberEntryLength(final RaftMember raftMember) {
    final String id = raftMember.memberId().id();
    return NewMembersDecoder.sbeBlockLength()
        + NewMembersDecoder.memberIdHeaderLength()
        + encodedLength(id);
  }

  private int getOldMemberEntryLength(final RaftMember raftMember) {
    final String id = raftMember.memberId().id();
    return OldMembersDecoder.sbeBlockLength()
        + OldMembersDecoder.memberIdHeaderLength()
        + encodedLength(id);
  }

  private int getFencedEntryLength(final FencedMember fenced) {
    final String id = fenced.memberId().id();
    return FencedDecoder.sbeBlockLength()
        + FencedDecoder.memberIdHeaderLength()
        + encodedLength(id);
  }

  // the member ids are written as UTF-8, so a character outside ASCII takes more than one byte
  private static int encodedLength(final String id) {
    return id == null ? 0 : id.getBytes(StandardCharsets.UTF_8).length;
  }

  private int writeRaftFrame(
      final long term,
      final EntryType entryType,
      final MutableDirectBuffer buffer,
      final int offset) {
    headerEncoder
        .wrap(buffer, offset)
        .blockLength(raftLogEntryEncoder.sbeBlockLength())
        .templateId(raftLogEntryEncoder.sbeTemplateId())
        .schemaId(raftLogEntryEncoder.sbeSchemaId())
        .version(raftLogEntryEncoder.sbeSchemaVersion());
    raftLogEntryEncoder.wrap(buffer, offset + headerEncoder.encodedLength());
    raftLogEntryEncoder.term(term);
    raftLogEntryEncoder.type(entryType);

    return headerEncoder.encodedLength() + raftLogEntryEncoder.encodedLength();
  }
}
