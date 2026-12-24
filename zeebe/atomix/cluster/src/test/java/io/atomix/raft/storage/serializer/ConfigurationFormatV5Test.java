/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.storage.serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftError;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.impl.RaftNamespaces;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.system.Configuration;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/**
 * Version 5 of the configuration format adds an incarnation for each member, a fence list and a
 * membership version. The hex strings are bytes that the code before version 5 wrote, so that they
 * pin what a broker that upgrades finds on its disk and on the wire.
 */
final class ConfigurationFormatV5Test {

  private static final Instant UPDATED = Instant.ofEpochMilli(1_700_000_000_000L);

  // RaftLogEntry of term 8 with ConfigurationEntry: timestamp 1700000000123, new members 0
  // (ACTIVE) and 1 (PASSIVE), old member 0 (ACTIVE)
  private static final String V4_CONFIGURATION_ENTRY =
      "090001000800040008000000000000000108000400080004007b68e5cf8b010000090002030068e5"
          + "cf8b0100000100000030010068e5cf8b0100000100000031090001030068e5cf8b01000001000000"
          + "30";
  private static final String V4_CONF_FILE =
      "0119000500080004000c000000000000000800000000000000c869e5cf8b01000000090002030068"
          + "e5cf8b0100000100000030010068e5cf8b0100000100000031090000";
  private static final String V4_CONF_FILE_JOINT =
      "0119000500080004000d000000000000000800000000000000156be5cf8b01000000090002030068"
          + "e5cf8b0100000100000030010068e5cf8b0100000100000031090001030068e5cf8b010000010000"
          + "0030";
  private static final String V4_CONFIGURE_REQUEST =
      "f60307636f6e66696775726174696f6e546572ed696e6465f86c65616465f26d656d626572f36f6c"
          + "644d656d626572f3746572ed74696d657374616df0011000011800028230001d26838b0400046861"
          + "73e869e4747970e5757064617465e405c08b8bef021e001c8c04036964656e7469666965f26e6f64"
          + "654964f87a6f6ee5030382300504000201000403000180020100030001040900070180e2cfaa0600"
          + "06000499cfb1780800068c04030382310504000201020403000180020100030001020900070180e2"
          + "cfaa0600010000022601000110000690a7abfef96200";
  private static final String V4_RECONFIGURE_REQUEST =
      "f8030466726fed696e6465f86d656d626572f3746572ed028230000118001d28838b040004686173"
          + "e869e4747970e5757064617465e405c08b8bef021e001c8c04036964656e7469666965f26e6f6465"
          + "4964f87a6f6ee5030382300504000201000403000180020100030001040900070180e2cfaa060006"
          + "000499cfb1780800068c04030382310504000201020403000180020100030001020900070180e2cf"
          + "aa0600010000011000";
  private static final String V4_FORCE_CONFIGURE_REQUEST =
      "9b040566726fed696e6465f86d656d626572f3746572ed74696d657374616df0028230000118001d"
          + "28838b040004686173e869e4747970e5757064617465e405c08b8bef021e001c8c04036964656e74"
          + "69666965f26e6f64654964f87a6f6ee5030382300504000201000403000180020100030001040900"
          + "070180e2cfaa060006000499cfb1780800068c040303823105040002010204030001800201000300"
          + "01020900070180e2cfaa06000100000110000690a7abfef96200";

  // .conf file of the configuration at index 12, term 8, time 1700000000456, members 0 (ACTIVE)
  // and 1 (PASSIVE), not forced
  // the same at index 13, time 1700000000789 and old member 0 (ACTIVE), a joint configuration
  // the requests of a configuration at index 12 in term 8, as members before version 5 sent them

  private final RaftEntrySerializer entrySerializer = new RaftEntrySBESerializer();
  private final MetaStoreSerializer metaStoreSerializer = new MetaStoreSerializer();

  @Test
  void shouldReadTheConfigurationEntryOfVersion4WithoutIncarnationsFencedMembersAndVersion() {
    // given
    final var bytes = new UnsafeBuffer(HexFormat.of().parseHex(V4_CONFIGURATION_ENTRY));

    // when
    final var entry = entrySerializer.readRaftLogEntry(bytes);

    // then
    assertThat(entry.term()).isEqualTo(8L);
    final var configuration = (ConfigurationEntry) entry.entry();
    assertThat(configuration.timestamp()).isEqualTo(1_700_000_000_123L);
    assertThat(configuration.newMembers())
        .extracting(m -> m.memberId().id(), RaftMember::getType, RaftMember::incarnation)
        .containsExactly(tuple("0", Type.ACTIVE, 0L), tuple("1", Type.PASSIVE, 0L));
    assertThat(configuration.oldMembers())
        .extracting(m -> m.memberId().id(), RaftMember::getType, RaftMember::incarnation)
        .containsExactly(tuple("0", Type.ACTIVE, 0L));
    assertThat(configuration.fenced()).isEmpty();
    assertThat(configuration.membershipVersion()).isZero();
  }

  @Test
  void shouldWriteAndReadTheIncarnationsFencedMembersAndMembershipVersionOfAnEntry() {
    // given
    final var written =
        new ConfigurationEntry(
            1_700_000_000_123L,
            List.of(
                new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 0L),
                new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, UPDATED, 5L)),
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 0L)),
            List.of(
                new FencedMember(MemberId.from("2"), 1L),
                new FencedMember(MemberId.from("node-3"), 9_000_000_000L)),
            42L);
    final var buffer = new ExpandableArrayBuffer();

    // when
    final int length = entrySerializer.writeConfigurationEntry(8L, written, buffer, 0);
    final var read = entrySerializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length));

    // then
    assertThat(entrySerializer.getConfigurationEntrySerializedLength(written)).isEqualTo(length);
    final var configuration = (ConfigurationEntry) read.entry();
    assertThat(configuration.newMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactly(tuple("0", 0L), tuple("1", 5L));
    assertThat(configuration.oldMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactly(tuple("0", 0L));
    assertThat(configuration.fenced())
        .containsExactly(
            new FencedMember(MemberId.from("2"), 1L),
            new FencedMember(MemberId.from("node-3"), 9_000_000_000L));
    assertThat(configuration.membershipVersion()).isEqualTo(42L);
  }

  @Test
  void shouldWriteTheCurrentVersionWithEmptyValuesForAnEntryWithoutTheNewFields() {
    // given - what a data partition writes
    final var written =
        new ConfigurationEntry(
            1L, List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED)));
    final var buffer = new ExpandableArrayBuffer();

    // when
    final int length = entrySerializer.writeConfigurationEntry(1L, written, buffer, 0);
    final var configuration =
        (ConfigurationEntry)
            entrySerializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length)).entry();

    // then
    final var header = new MessageHeaderDecoder().wrap(buffer, 0);
    assertThat(header.version()).isEqualTo(ConfigurationEntryDecoder.SCHEMA_VERSION);
    final var configurationHeader =
        new MessageHeaderDecoder()
            .wrap(buffer, MessageHeaderDecoder.ENCODED_LENGTH + header.blockLength());
    assertThat(configurationHeader.templateId()).isEqualTo(ConfigurationEntryDecoder.TEMPLATE_ID);
    assertThat(configurationHeader.version()).isEqualTo(ConfigurationEntryDecoder.SCHEMA_VERSION);
    assertThat(configuration.newMembers()).extracting(RaftMember::incarnation).containsExactly(0L);
    assertThat(configuration.fenced()).isEmpty();
    assertThat(configuration.membershipVersion()).isZero();
  }

  @Test
  void shouldKeepAnIncarnationAndAMembershipVersionOfAllOnesBitsOfAnEntry() {
    // given - -1 is the null value of uint64, and a valid value of version 5
    final var written =
        new ConfigurationEntry(
            1_700_000_000_123L,
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, -1L)),
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, -1L)),
            List.of(new FencedMember(MemberId.from("2"), -1L)),
            -1L);
    final var buffer = new ExpandableArrayBuffer();

    // when
    final int length = entrySerializer.writeConfigurationEntry(8L, written, buffer, 0);
    final var configuration =
        (ConfigurationEntry)
            entrySerializer.readRaftLogEntry(new UnsafeBuffer(buffer, 0, length)).entry();

    // then
    assertThat(configuration.newMembers()).extracting(RaftMember::incarnation).containsExactly(-1L);
    assertThat(configuration.oldMembers()).extracting(RaftMember::incarnation).containsExactly(-1L);
    assertThat(configuration.fenced()).containsExactly(new FencedMember(MemberId.from("2"), -1L));
    assertThat(configuration.membershipVersion()).isEqualTo(-1L);
  }

  @Test
  void shouldReadTheConfigurationFileOfVersion4WithoutIncarnationsFencedMembersAndVersion() {
    // given
    final var file = ByteBuffer.wrap(HexFormat.of().parseHex(V4_CONF_FILE));
    final var joint = ByteBuffer.wrap(HexFormat.of().parseHex(V4_CONF_FILE_JOINT));

    // when
    final var configuration = metaStoreSerializer.readConfiguration(file);
    final var jointConfiguration = metaStoreSerializer.readConfiguration(joint);

    // then
    assertThat(configuration.index()).isEqualTo(12L);
    assertThat(configuration.term()).isEqualTo(8L);
    assertThat(configuration.time()).isEqualTo(1_700_000_000_456L);
    assertThat(configuration.force()).isFalse();
    assertThat(configuration.newMembers())
        .extracting(m -> m.memberId().id(), RaftMember::getType, RaftMember::incarnation)
        .containsExactly(tuple("0", Type.ACTIVE, 0L), tuple("1", Type.PASSIVE, 0L));
    assertThat(configuration.oldMembers()).isEmpty();
    assertThat(configuration.fenced()).isEmpty();
    assertThat(configuration.membershipVersion()).isZero();
    assertThat(jointConfiguration.index()).isEqualTo(13L);
    assertThat(jointConfiguration.oldMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactly(tuple("0", 0L));
    assertThat(jointConfiguration.fenced()).isEmpty();
    assertThat(jointConfiguration.membershipVersion()).isZero();
  }

  @Test
  void shouldWriteAndReadTheIncarnationsFencedMembersAndMembershipVersionOfAConfigurationFile() {
    // given
    final var written =
        new Configuration(
            12L,
            8L,
            1_700_000_000_456L,
            List.of(
                new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 2L),
                new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, UPDATED, 5L)),
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 1L)),
            false,
            List.of(new FencedMember(MemberId.from("2"), 1L)),
            42L);

    // when
    final var read =
        metaStoreSerializer.readConfiguration(
            metaStoreSerializer.writeConfiguration(written).rewind());

    // then
    assertThat(read.newMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactly(tuple("0", 2L), tuple("1", 5L));
    assertThat(read.oldMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactly(tuple("0", 1L));
    assertThat(read.fenced()).containsExactly(new FencedMember(MemberId.from("2"), 1L));
    assertThat(read.membershipVersion()).isEqualTo(42L);
  }

  @Test
  void shouldKeepAnIncarnationAndAMembershipVersionOfAllOnesBitsOfAConfigurationFile() {
    // given - -1 is the null value of uint64, and a valid value of version 5
    final var written =
        new Configuration(
            12L,
            8L,
            1_700_000_000_456L,
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, -1L)),
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, -1L)),
            false,
            List.of(new FencedMember(MemberId.from("2"), -1L)),
            -1L);

    // when
    final var read =
        metaStoreSerializer.readConfiguration(
            metaStoreSerializer.writeConfiguration(written).rewind());

    // then
    assertThat(read.newMembers()).extracting(RaftMember::incarnation).containsExactly(-1L);
    assertThat(read.oldMembers()).extracting(RaftMember::incarnation).containsExactly(-1L);
    assertThat(read.fenced()).containsExactly(new FencedMember(MemberId.from("2"), -1L));
    assertThat(read.membershipVersion()).isEqualTo(-1L);
  }

  @Test
  void shouldKeepMoreFencedMembersThanAUint8CountHoldsInAConfigurationFile() {
    // given - fenced members are never removed, so the list keeps growing
    final var fenced =
        IntStream.range(0, 300)
            .mapToObj(i -> new FencedMember(MemberId.from("fenced-" + i), i))
            .toList();
    final var written =
        new Configuration(
            12L,
            8L,
            1_700_000_000_456L,
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 3L)),
            List.of(),
            false,
            fenced,
            42L);

    // when
    final var read =
        metaStoreSerializer.readConfiguration(
            metaStoreSerializer.writeConfiguration(written).rewind());

    // then
    assertThat(read.fenced()).containsExactlyElementsOf(fenced);
  }

  @Test
  void shouldRejectAConfigurationFileWithAFencedEntryShorterThanVersion5() {
    // given - a fenced entry of 4 bytes, so its incarnation would be read from its memberId
    final var file = writeFileWithOneMemberAndOneFence();
    file.putShort(fencedGroupOffset(file), (short) 4);

    // when, then
    assertThatThrownBy(() -> metaStoreSerializer.readConfiguration(file.byteBuffer().rewind()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("fenced entries of the configuration file to have at least 8 bytes");
  }

  @Test
  void shouldRejectAConfigurationFileOfVersion5WithTheBlockOfVersion4() {
    // given - the block of version 4, so the membership version would be read from the members
    final var file = writeFileWithOneMemberAndOneFence();
    file.putShort(MetaStoreSerializer.VERSION_LENGTH, (short) 25);

    // when, then
    assertThatThrownBy(() -> metaStoreSerializer.readConfiguration(file.byteBuffer().rewind()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("block of at least 33 bytes, but got 25 bytes");
  }

  @Test
  void shouldRejectAConfigurationFileWithAMemberEntryShorterThanVersion5() {
    // given - a member entry of version 4, so its incarnation would be read from its memberId
    final var file = writeFileWithOneMemberAndOneFence();
    file.putShort(newMembersGroupOffset(file), (short) 9);

    // when, then
    assertThatThrownBy(() -> metaStoreSerializer.readConfiguration(file.byteBuffer().rewind()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("newMembers entries of the configuration file to have at least 17");
  }

  @Test
  void shouldSendTheRequestsAndTheResponseBuiltWithTheirConstructorsAndAnImmutableFenceList() {
    // given - Kryo cannot write the list of List.of
    final var members =
        new HashSet<RaftMember>(
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 4L)));
    final var fenced = List.of(new FencedMember(MemberId.from("2"), 1L));
    final var messages =
        List.of(
            new ConfigureRequest(
                8L, "0", 12L, 1L, new ArrayList<>(members), new ArrayList<>(), 8L, fenced, 42L),
            new ReconfigureRequest(new ArrayList<>(members), 12L, 8L, "0", fenced, 42L),
            new ForceConfigureRequest(8L, 12L, 1L, members, "0", fenced, 42L),
            new ReconfigureResponse(
                RaftResponse.Status.OK, null, 12L, 8L, 1L, new ArrayList<>(members), fenced, 42L));

    // when
    final var read =
        messages.stream()
            .map(
                message ->
                    RaftNamespaces.RAFT_PROTOCOL.deserialize(
                        RaftNamespaces.RAFT_PROTOCOL.serialize(message)))
            .toList();

    // then
    assertThat(read).isEqualTo(messages);
  }

  @Test
  void shouldKeepThatARequestIsAFencedNoticeOnTheWire() {
    // given
    final var members =
        List.<RaftMember>of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 4L));
    final var fenced = List.of(new FencedMember(MemberId.from("2"), 1L));
    final var notice =
        ConfigureRequest.builder()
            .withTerm(8)
            .withConfigurationTerm(8)
            .withLeader(MemberId.from("0"))
            .withIndex(12)
            .withTime(1_700_000_000_456L)
            .withNewMembers(new ArrayList<>(members))
            .withOldMembers(new ArrayList<>())
            .withFenced(fenced)
            .withMembershipVersion(42L)
            .withCommitted(true)
            .build();

    // when
    final var read =
        RaftNamespaces.RAFT_PROTOCOL.<ConfigureRequest>deserialize(
            RaftNamespaces.RAFT_PROTOCOL.serialize(notice));

    // then it is still a notice of the committed configuration, not an ordinary configuration
    assertThat(read.committed()).isTrue();
    assertThat(read).isEqualTo(notice);
  }

  @Test
  void shouldCarryTheTermOfAConfigureResponse() {
    // given a rejection by a member of a later term, and a response that has no term
    final var rejection =
        ConfigureResponse.builder()
            .withStatus(RaftResponse.Status.ERROR)
            .withError(RaftError.Type.ILLEGAL_MEMBER_STATE, "stale")
            .withTerm(6L)
            .build();
    final var withoutTerm = new ConfigureResponse(RaftResponse.Status.OK, null);

    // when
    final var rejectionRead =
        RaftNamespaces.RAFT_PROTOCOL.<ConfigureResponse>deserialize(
            RaftNamespaces.RAFT_PROTOCOL.serialize(rejection));
    final var withoutTermRead =
        RaftNamespaces.RAFT_PROTOCOL.<ConfigureResponse>deserialize(
            RaftNamespaces.RAFT_PROTOCOL.serialize(withoutTerm));

    // then the leader can learn the term, and a response without it reads as 0
    assertThat(rejectionRead.term()).isEqualTo(6L);
    assertThat(withoutTermRead.term()).isZero();
  }

  /**
   * The .conf file of a configuration with member 0 and fenced member 2, after the version byte.
   */
  private UnsafeBuffer writeFileWithOneMemberAndOneFence() {
    final var written =
        new Configuration(
            12L,
            8L,
            1_700_000_000_456L,
            List.of(new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 3L)),
            List.of(),
            false,
            List.of(new FencedMember(MemberId.from("2"), 1L)),
            42L);
    final var bytes = metaStoreSerializer.writeConfiguration(written).rewind();
    final var copy = ByteBuffer.allocate(bytes.remaining());
    copy.put(bytes).flip();
    return new UnsafeBuffer(copy);
  }

  private static int newMembersGroupOffset(final UnsafeBuffer file) {
    final var header = new MessageHeaderDecoder().wrap(file, MetaStoreSerializer.VERSION_LENGTH);
    return MetaStoreSerializer.VERSION_LENGTH
        + MessageHeaderDecoder.ENCODED_LENGTH
        + header.blockLength();
  }

  /** After the one new member of 17 bytes and its memberId of 1 byte, and no old members. */
  private static int fencedGroupOffset(final UnsafeBuffer file) {
    return newMembersGroupOffset(file) + 3 + 17 + 4 + 1 + 3;
  }

  @Test
  void shouldReadTheRequestsOfAMemberBeforeVersion5WithoutFencedMembersAndVersion() {
    // when
    final var configure = deserialize(V4_CONFIGURE_REQUEST, ConfigureRequest.class);
    final var reconfigure = deserialize(V4_RECONFIGURE_REQUEST, ReconfigureRequest.class);
    final var force = deserialize(V4_FORCE_CONFIGURE_REQUEST, ForceConfigureRequest.class);

    // then
    assertThat(configure.newMembers()).extracting(m -> m.memberId().id()).containsExactly("0", "1");
    assertThat(configure.fenced()).isEmpty();
    assertThat(configure.membershipVersion()).isZero();
    assertThat(configure.committed()).isFalse();
    assertThat(reconfigure.members())
        .extracting(m -> m.memberId().id())
        .containsExactlyInAnyOrder("0", "1");
    assertThat(reconfigure.members()).extracting(RaftMember::incarnation).containsOnly(0L);
    assertThat(reconfigure.fenced()).isEmpty();
    assertThat(reconfigure.membershipVersion()).isZero();
    assertThat(force.newMembers())
        .extracting(m -> m.memberId().id())
        .containsExactlyInAnyOrder("0", "1");
    assertThat(force.fenced()).isEmpty();
    assertThat(force.membershipVersion()).isZero();
  }

  @Test
  void shouldCarryTheIncarnationsFencedMembersAndVersionInTheRequests() {
    // given
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, UPDATED, 4L),
            new DefaultRaftMember(MemberId.from("1"), Type.PASSIVE, UPDATED, 5L));
    final var fenced = List.of(new FencedMember(MemberId.from("2"), 1L));
    final var configure =
        ConfigureRequest.builder()
            .withTerm(8)
            .withConfigurationTerm(8)
            .withLeader(MemberId.from("0"))
            .withIndex(12)
            .withTime(1_700_000_000_456L)
            .withNewMembers(new ArrayList<>(members))
            .withOldMembers(new ArrayList<>())
            .withFenced(fenced)
            .withMembershipVersion(42L)
            .build();
    final var reconfigure =
        ReconfigureRequest.builder()
            .withIndex(12)
            .withTerm(8)
            .withMembers(members)
            .withFenced(fenced)
            .withMembershipVersion(42L)
            .from("0")
            .build();
    final var force =
        ForceConfigureRequest.builder()
            .withTerm(8)
            .withIndex(12)
            .withTime(1_700_000_000_456L)
            .withNewMembers(new HashSet<>(members))
            .withFenced(fenced)
            .withMembershipVersion(42L)
            .from(MemberId.from("0"))
            .build();

    // when
    final var configureRead =
        RaftNamespaces.RAFT_PROTOCOL.<ConfigureRequest>deserialize(
            RaftNamespaces.RAFT_PROTOCOL.serialize(configure));
    final var reconfigureRead =
        RaftNamespaces.RAFT_PROTOCOL.<ReconfigureRequest>deserialize(
            RaftNamespaces.RAFT_PROTOCOL.serialize(reconfigure));
    final var forceRead =
        RaftNamespaces.RAFT_PROTOCOL.<ForceConfigureRequest>deserialize(
            RaftNamespaces.RAFT_PROTOCOL.serialize(force));

    // then
    assertThat(configureRead.newMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactly(tuple("0", 4L), tuple("1", 5L));
    assertThat(configureRead.fenced()).isEqualTo(fenced);
    assertThat(configureRead.membershipVersion()).isEqualTo(42L);
    assertThat(reconfigureRead.members())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactlyInAnyOrder(tuple("0", 4L), tuple("1", 5L));
    assertThat(reconfigureRead.fenced()).isEqualTo(fenced);
    assertThat(reconfigureRead.membershipVersion()).isEqualTo(42L);
    assertThat(forceRead.newMembers())
        .extracting(m -> m.memberId().id(), RaftMember::incarnation)
        .containsExactlyInAnyOrder(tuple("0", 4L), tuple("1", 5L));
    assertThat(forceRead.fenced()).isEqualTo(fenced);
    assertThat(forceRead.membershipVersion()).isEqualTo(42L);
  }

  private static <T> T deserialize(final String hex, final Class<T> type) {
    return type.cast(RaftNamespaces.RAFT_PROTOCOL.deserialize(HexFormat.of().parseHex(hex)));
  }
}
