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

import static io.atomix.raft.storage.serializer.SerializerUtil.getRaftMemberType;
import static io.atomix.raft.storage.serializer.SerializerUtil.getSBEType;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.storage.serializer.ConfigurationDecoder.NewMembersDecoder;
import io.atomix.raft.storage.serializer.ConfigurationDecoder.OldMembersDecoder;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.storage.system.MetaStoreRecord;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.ArrayList;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

public class MetaStoreSerializer {

  public static final ByteOrder ENDIANESS = ByteOrder.LITTLE_ENDIAN;
  public static final int VERSION_LENGTH = Byte.BYTES;
  public static final byte VERSION = 1;
  private final ByteBuffer metaByteBuffer = ByteBuffer.allocate(256).order(ENDIANESS);
  private final UnsafeBuffer metaBuffer = new UnsafeBuffer(metaByteBuffer);
  private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
  private final ConfigurationEncoder configurationEncoder = new ConfigurationEncoder();
  private final MetaEncoder metaEncoder = new MetaEncoder();
  private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
  private final ConfigurationDecoder configurationDecoder = new ConfigurationDecoder();
  private final MetaDecoder metaDecoder = new MetaDecoder();

  public MetaStoreSerializer() {
    metaBuffer.putByte(0, VERSION);
  }

  public ByteBuffer metaByteBuffer() {
    return metaByteBuffer.position(0);
  }

  public final ByteBuffer writeConfiguration(final Configuration configuration) {
    final var buffer = new ExpandableArrayBuffer(256);
    buffer.putByte(0, VERSION);
    configurationEncoder.wrapAndApplyHeader(buffer, VERSION_LENGTH, headerEncoder);

    configurationEncoder
        .index(configuration.index())
        .term(configuration.term())
        .timestamp(configuration.time())
        .force(configuration.force() ? BooleanType.TRUE : BooleanType.FALSE)
        .membershipVersion(configuration.membershipVersion());

    final var newMembersEncoder =
        configurationEncoder.newMembersCount(configuration.newMembers().size());
    for (final RaftMember member : configuration.newMembers()) {
      final var memberId = member.memberId().id();
      newMembersEncoder
          .next()
          .type(getSBEType(member.getType()))
          .updated(member.getLastUpdated().toEpochMilli())
          .incarnation(member.incarnation())
          .memberId(memberId);
    }

    final var oldMembersEncoder =
        configurationEncoder.oldMembersCount(configuration.oldMembers().size());
    for (final RaftMember member : configuration.oldMembers()) {
      final var memberId = member.memberId().id();
      oldMembersEncoder
          .next()
          .type(getSBEType(member.getType()))
          .updated(member.getLastUpdated().toEpochMilli())
          .incarnation(member.incarnation())
          .memberId(memberId);
    }

    final var fencedEncoder = configurationEncoder.fencedCount(configuration.fenced().size());
    for (final FencedMember fenced : configuration.fenced()) {
      fencedEncoder.next().incarnation(fenced.incarnation()).memberId(fenced.memberId().id());
    }

    final int totalLength =
        VERSION_LENGTH + headerEncoder.encodedLength() + configurationEncoder.encodedLength();
    final ByteBuffer bb = ByteBuffer.allocateDirect(totalLength);
    buffer.getBytes(0, bb, totalLength);
    return bb;
  }

  public Configuration readConfiguration(final ByteBuffer bb) {
    final var buffer = new UnsafeBuffer(bb);
    try {
      configurationDecoder.wrapAndApplyHeader(buffer, VERSION_LENGTH, headerDecoder);
    } catch (final IllegalStateException e) {
      return null;
    }

    final long index = configurationDecoder.index();
    final long term = configurationDecoder.term();
    final long timestamp = configurationDecoder.timestamp();
    final boolean force = BooleanType.TRUE.equals(configurationDecoder.force());

    final var newMembersDecoder = configurationDecoder.newMembers();
    final var newMembers = new ArrayList<RaftMember>(newMembersDecoder.count());
    for (final var member : newMembersDecoder) {
      final RaftMember.Type type = getRaftMemberType(member.type());
      final Instant updated = Instant.ofEpochMilli(member.updated());
      final var memberId = member.memberId();
      final long incarnation =
          unsetAsZero(member.incarnation(), NewMembersDecoder.incarnationNullValue());
      newMembers.add(new DefaultRaftMember(MemberId.from(memberId), type, updated, incarnation));
    }

    final var oldMembersDecoder = configurationDecoder.oldMembers();
    final var oldMembers = new ArrayList<RaftMember>(oldMembersDecoder.count());
    for (final var member : oldMembersDecoder) {
      final RaftMember.Type type = getRaftMemberType(member.type());
      final Instant updated = Instant.ofEpochMilli(member.updated());
      final var memberId = member.memberId();
      final long incarnation =
          unsetAsZero(member.incarnation(), OldMembersDecoder.incarnationNullValue());
      oldMembers.add(new DefaultRaftMember(MemberId.from(memberId), type, updated, incarnation));
    }

    final var fencedDecoder = configurationDecoder.fenced();
    final var fenced = new ArrayList<FencedMember>(fencedDecoder.count());
    for (final var entry : fencedDecoder) {
      fenced.add(new FencedMember(MemberId.from(entry.memberId()), entry.incarnation()));
    }
    // version 4 files have no membership version
    final long membershipVersion =
        unsetAsZero(
            configurationDecoder.membershipVersion(),
            ConfigurationDecoder.membershipVersionNullValue());

    return new Configuration(
        index, term, timestamp, newMembers, oldMembers, force, fenced, membershipVersion);
  }

  /** What a version before the field's {@code sinceVersion} wrote is 0. */
  private static long unsetAsZero(final long value, final long nullValue) {
    return value == nullValue ? 0L : value;
  }

  public void writeTerm(final long term) {
    metaEncoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerEncoder);
    metaEncoder.term(term);
  }

  public long readTerm() {
    metaDecoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerDecoder);
    return metaDecoder.term();
  }

  public void writeVotedFor(final String memberId) {
    metaEncoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerEncoder);
    metaEncoder.votedFor(memberId);
  }

  public String readVotedFor() {
    metaDecoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerDecoder);
    return metaDecoder.votedFor();
  }

  public long readLastFlushedIndex() {
    metaDecoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerDecoder);
    return metaDecoder.lastFlushedIndex();
  }

  public void writeLastFlushedIndex(final long index) {
    metaEncoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerEncoder);
    metaEncoder.lastFlushedIndex(index);
  }

  public void writeCommitIndex(final long index) {
    metaEncoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerEncoder);
    metaEncoder.commitIndex(index);
  }

  public MetaStoreRecord readRecord() {
    metaDecoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerDecoder);
    final var term = metaDecoder.term();
    final var lastFlushedIndex = metaDecoder.lastFlushedIndex();
    final var commitIndex = commitIndexOrDefault(metaDecoder.commitIndex());
    final var votedFor = metaDecoder.votedForLength() == 0 ? null : metaDecoder.votedFor();
    return new MetaStoreRecord(term, lastFlushedIndex, commitIndex, votedFor);
  }

  public void writeRecord(final MetaStoreRecord record) {
    metaEncoder.wrapAndApplyHeader(metaBuffer, VERSION_LENGTH, headerEncoder);
    metaEncoder
        .term(record.term())
        .lastFlushedIndex(record.lastFlushedIndex())
        .commitIndex(record.commitIndex())
        .votedFor(record.votedFor());
  }

  private long commitIndexOrDefault(final long serializedCommitIndex) {
    return serializedCommitIndex == MetaDecoder.commitIndexNullValue() ? 0 : serializedCommitIndex;
  }
}
