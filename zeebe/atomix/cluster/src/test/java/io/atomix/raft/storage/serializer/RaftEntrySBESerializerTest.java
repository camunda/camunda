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

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Test;

public class RaftEntrySBESerializerTest {

  final RaftEntrySerializer serializer = new RaftEntrySBESerializer();
  final MutableDirectBuffer buffer = new ExpandableArrayBuffer();

  @Test
  public void shouldCalculateActualApplicationEntrySize() {
    // given
    final byte[] data = "Test".getBytes();
    final SerializedApplicationEntry applicationEntry =
        new SerializedApplicationEntry(1, 2, new UnsafeBuffer(data));

    // when
    final int writtenBytes = serializer.writeApplicationEntry(5, applicationEntry, buffer, 0);

    // then
    assertThat(serializer.getApplicationEntrySerializedLength(applicationEntry))
        .isEqualTo(writtenBytes);
  }

  @Test
  public void shouldWriteApplicationEntry() {
    // given
    final byte[] data = "Test".getBytes();
    final SerializedApplicationEntry applicationEntryWritten =
        new SerializedApplicationEntry(1, 2, new UnsafeBuffer(data));
    final RaftLogEntry raftLogEntryExpected = new RaftLogEntry(5, applicationEntryWritten);

    // when
    final int length = serializer.writeApplicationEntry(5, applicationEntryWritten, buffer, 0);
    final RaftLogEntry raftLogEntryRead =
        serializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length));

    assertThat(raftLogEntryRead.isApplicationEntry()).isTrue();

    final ApplicationEntry applicationEntryRead = raftLogEntryRead.getApplicationEntry();

    // then
    assertThat(applicationEntryRead).isEqualTo(applicationEntryWritten);
    assertThat(raftLogEntryRead).isEqualTo(raftLogEntryExpected);
  }

  @Test
  public void shouldWriteApplicationEntryAtAnyOffset() {
    // given
    final int offset = 10;
    final byte[] data = "Test".getBytes();
    final SerializedApplicationEntry applicationEntryWritten =
        new SerializedApplicationEntry(1, 2, new UnsafeBuffer(data));
    final RaftLogEntry raftLogEntryExpected = new RaftLogEntry(5, applicationEntryWritten);

    // when
    final var length = serializer.writeApplicationEntry(5, applicationEntryWritten, buffer, offset);
    final RaftLogEntry raftLogEntryRead =
        serializer.readRaftLogEntry(new UnsafeBuffer(buffer, offset, length));

    assertThat(raftLogEntryRead.isApplicationEntry()).isTrue();

    final ApplicationEntry applicationEntryRead = raftLogEntryRead.getApplicationEntry();

    // then
    assertThat(applicationEntryRead).isEqualTo(applicationEntryWritten);
    assertThat(raftLogEntryRead).isEqualTo(raftLogEntryExpected);
  }

  @Test
  public void shouldCalculateActualInitialEntrySize() {
    // given
    final InitialEntry initialEntry = new InitialEntry();

    // when
    final int writtenBytes = serializer.writeInitialEntry(5, initialEntry, buffer, 0);

    // then
    assertThat(serializer.getInitialEntrySerializedLength()).isEqualTo(writtenBytes);
  }

  @Test
  public void shouldWriteInitialEntry() {
    // given
    final InitialEntry initialEntryWritten = new InitialEntry();
    final RaftLogEntry raftLogEntryExpected = new RaftLogEntry(5, initialEntryWritten);

    // when
    final int length = serializer.writeInitialEntry(5, initialEntryWritten, buffer, 0);
    final RaftLogEntry raftLogEntryRead =
        serializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length));

    assertThat(raftLogEntryRead.isInitialEntry()).isTrue();
    assertThat(raftLogEntryRead).isEqualTo(raftLogEntryExpected);
  }

  @Test
  public void shouldWriteInitialEntryAtAnyOffset() {
    // given
    final int offset = 10;
    final InitialEntry initialEntryWritten = new InitialEntry();
    final RaftLogEntry raftLogEntryExpected = new RaftLogEntry(5, initialEntryWritten);

    // when
    final var length = serializer.writeInitialEntry(5, initialEntryWritten, buffer, offset);
    final RaftLogEntry raftLogEntryRead =
        serializer.readRaftLogEntry(new UnsafeBuffer(buffer, offset, length));

    assertThat(raftLogEntryRead.isInitialEntry()).isTrue();
    assertThat(raftLogEntryExpected).isEqualTo(raftLogEntryRead);
  }

  @Test
  public void shouldCalculateActualConfigurationEntrySize() {
    // given
    final Set<RaftMember> members =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(123456L)),
            new DefaultRaftMember(
                MemberId.from("222"), Type.PASSIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from(""), Type.PASSIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(
                MemberId.from("hello1"), Type.PROMOTABLE, Instant.ofEpochMilli(123458L)));
    final ConfigurationEntry configurationEntry = new ConfigurationEntry(1234L, members);

    // when
    final int writtenBytes = serializer.writeConfigurationEntry(5, configurationEntry, buffer, 0);

    // then
    assertThat(serializer.getConfigurationEntrySerializedLength(configurationEntry))
        .isEqualTo(writtenBytes);
  }

  @Test
  public void shouldCalculateTheSizeOfAConfigurationEntryWithIdsOutsideAscii() {
    // given member ids that take more bytes in UTF-8 than they have characters
    final ConfigurationEntry configurationEntry =
        new ConfigurationEntry(
            1234L,
            Set.of(
                new DefaultRaftMember(
                    MemberId.from("nœud-1"), Type.ACTIVE, Instant.ofEpochMilli(123456L))),
            Set.of(
                new DefaultRaftMember(
                    MemberId.from("knoten-ü"), Type.ACTIVE, Instant.ofEpochMilli(123457L))),
            List.of(new FencedMember(MemberId.from("ノード-3"), 2L)),
            7L);

    // when
    final int writtenBytes = serializer.writeConfigurationEntry(5, configurationEntry, buffer, 0);
    final var read =
        serializer
            .readRaftLogEntry(new UnsafeBuffer(buffer, 0, writtenBytes))
            .getConfigurationEntry();

    // then the calculated size is the written one, so the journal reserves enough for the entry
    assertThat(serializer.getConfigurationEntrySerializedLength(configurationEntry))
        .isEqualTo(writtenBytes);
    assertThat(read.fenced()).containsExactly(new FencedMember(MemberId.from("ノード-3"), 2L));
    assertThat(read.newMembers())
        .extracting(member -> member.memberId().id())
        .containsExactly("nœud-1");
  }

  @Test
  public void shouldKeepMoreFencedMembersThanAUint8CountHolds() {
    // given - fenced members are never removed, so the list keeps growing
    final var fenced =
        IntStream.range(0, 300)
            .mapToObj(i -> new FencedMember(MemberId.from("fenced-" + i), i))
            .toList();
    final ConfigurationEntry configurationEntry =
        new ConfigurationEntry(
            1234L,
            Set.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, Instant.EPOCH)),
            Set.of(),
            fenced,
            7L);

    // when
    final int writtenBytes = serializer.writeConfigurationEntry(5, configurationEntry, buffer, 0);
    final var read =
        serializer
            .readRaftLogEntry(new UnsafeBuffer(buffer, 0, writtenBytes))
            .getConfigurationEntry();

    // then
    assertThat(serializer.getConfigurationEntrySerializedLength(configurationEntry))
        .isEqualTo(writtenBytes);
    assertThat(read.fenced()).containsExactlyElementsOf(fenced);
  }

  @Test
  public void shouldWriteConfigurationEntry() {
    // given
    final Set<RaftMember> members =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(123456L)),
            new DefaultRaftMember(MemberId.from("2"), Type.PASSIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(
                MemberId.from("3"), Type.PROMOTABLE, Instant.ofEpochMilli(123458L)));
    final ConfigurationEntry configurationEntryWritten = new ConfigurationEntry(1234L, members);

    // when
    final int length = serializer.writeConfigurationEntry(5, configurationEntryWritten, buffer, 0);
    final RaftLogEntry entryRead = serializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length));

    // then
    assertThat(entryRead.isConfigurationEntry()).isTrue();
    final var configurationEntryRead = entryRead.getConfigurationEntry();
    assertThat(configurationEntryRead.requiresJointConsensus()).isFalse();
    assertThat(configurationEntryRead.timestamp()).isEqualTo(configurationEntryWritten.timestamp());
    assertThat(configurationEntryRead.toString()).isEqualTo(configurationEntryWritten.toString());
  }

  @Test
  public void shouldWriteConfigurationEntryAtAnyOffset() {
    // given
    final int offset = 10;
    final Set<RaftMember> members =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(123456L)),
            new DefaultRaftMember(MemberId.from("2"), Type.PASSIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(
                MemberId.from("3"), Type.PROMOTABLE, Instant.ofEpochMilli(123458L)));
    final ConfigurationEntry configurationEntryWritten = new ConfigurationEntry(1234L, members);

    // when
    final var length =
        serializer.writeConfigurationEntry(5, configurationEntryWritten, buffer, offset);
    final RaftLogEntry entryRead =
        serializer.readRaftLogEntry(new UnsafeBuffer(buffer, offset, length));

    // then
    assertThat(entryRead.isConfigurationEntry()).isTrue();
    final var configurationEntryRead = entryRead.getConfigurationEntry();
    assertThat(configurationEntryRead.timestamp()).isEqualTo(configurationEntryWritten.timestamp());
    assertThat(configurationEntryRead.toString()).isEqualTo(configurationEntryWritten.toString());
  }

  @Test
  public void shouldWriteConfigurationEntryWithChangedMembers() {
    // given
    final Set<RaftMember> oldMembers =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(123456L)),
            new DefaultRaftMember(MemberId.from("2"), Type.ACTIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from("3"), Type.ACTIVE, Instant.ofEpochMilli(123458L)));
    final Set<RaftMember> newMembers =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(123456L)),
            new DefaultRaftMember(MemberId.from("2"), Type.ACTIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from("3"), Type.ACTIVE, Instant.ofEpochMilli(123458L)),
            new DefaultRaftMember(MemberId.from("4"), Type.ACTIVE, Instant.ofEpochMilli(123459L)));

    final ConfigurationEntry configurationEntryWritten =
        new ConfigurationEntry(1234L, oldMembers, newMembers);

    // when
    final int length = serializer.writeConfigurationEntry(5, configurationEntryWritten, buffer, 0);
    final RaftLogEntry entryRead = serializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length));

    // then
    assertThat(entryRead.isConfigurationEntry()).isTrue();
    final var configurationEntryRead = entryRead.getConfigurationEntry();
    assertThat(configurationEntryRead.requiresJointConsensus()).isTrue();
    assertThat(configurationEntryRead.timestamp()).isEqualTo(configurationEntryWritten.timestamp());
    assertThat(configurationEntryRead.toString()).isEqualTo(configurationEntryWritten.toString());
  }

  @Test
  public void shouldCalculateActualConfigurationEntrySizeWithOldAndNewMembers() {
    // given
    final Set<RaftMember> oldMembers =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.ofEpochMilli(123456L)),
            new DefaultRaftMember(MemberId.from("2"), Type.PASSIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from("3"), Type.PASSIVE, Instant.ofEpochMilli(123457L)));

    final Set<RaftMember> newMembers =
        Set.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("2"), Type.ACTIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from("3"), Type.ACTIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from("4"), Type.ACTIVE, Instant.ofEpochMilli(123457L)),
            new DefaultRaftMember(MemberId.from("5"), Type.ACTIVE, Instant.ofEpochMilli(123457L)));

    final ConfigurationEntry configurationEntry =
        new ConfigurationEntry(1234L, newMembers, oldMembers);

    // when
    final int writtenBytes = serializer.writeConfigurationEntry(5, configurationEntry, buffer, 0);

    // then
    assertThat(serializer.getConfigurationEntrySerializedLength(configurationEntry))
        .isEqualTo(writtenBytes);
  }

  @Test
  public void shouldRejectRaftEntryTypeFromNewerSchemaVersion() {
    // given: an initial entry rewritten as undefined type 9 of a newer schema version
    final int length = serializer.writeInitialEntry(5, new InitialEntry(), buffer, 0);
    final int versionOffset = 6;
    final int typeOffset = length - 1;
    buffer.putShort(versionOffset, (short) (RaftLogEntryDecoder.SCHEMA_VERSION + 1), LITTLE_ENDIAN);
    buffer.putByte(typeOffset, (byte) 9);

    // when, then
    assertThatThrownBy(() -> serializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length)))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessage("Unsupported Raft entry type 9");
  }
}
