/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftError;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.impl.RaftNamespaces;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.utils.serializer.Namespace;
import io.atomix.utils.serializer.Namespaces;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The requests and responses carry the incarnation of the sender. A message of a member that does
 * not know incarnations has none, and it is read as the incarnation 0 that every member of a
 * partition without replaced incarnations has.
 */
final class RaftIncarnationProtocolTest {

  // The bytes that a member wrote before the messages had the incarnation, written by the code of
  // the commit before it.
  private static final String POLL_REQUEST =
      "fc030463616e6469646174e56c6173744c6f67496e6465f86c6173744c6f67546572ed746572ed02823100010e00010400010600";
  private static final String POLL_RESPONSE =
      "fd030461636365707465e46572726ff27374617475f3746572ed010100010000010100010600";
  private static final String VOTE_REQUEST =
      "fe030463616e6469646174e56c6173744c6f67496e6465f86c6173744c6f67546572ed746572ed02823100010e00010400010600";
  private static final String VOTE_RESPONSE =
      "ff03046572726ff27374617475f3746572ed766f7465e4010000010100010600010100";
  private static final String APPEND_REQUEST =
      "950407636f6d6d6974496e6465f8656e74726965f36c65616465f2707265764c6f67496e6465f8707265764c6f67546572ed746572ed76657273696fee010a000226010002823100010c00010400010600010400";
  private static final String APPEND_RESPONSE =
      "810407636f6e66696775726174696f6e496e6465f86572726ff26c6173744c6f67496e6465f86c617374536e617073686f74496e6465f87374617475f37375636365656465e4746572ed010000010000010e00010000010100010100010600";
  private static final String CONFIGURE_RESPONSE = "f703026572726ff27374617475f3010000010100";
  private static final String INSTALL_RESPONSE =
      "fb03046572726ff27072656665727265644368756e6b53697ae5736e617073686f744e6f744e65656465e47374617475f301000002801000010000010100";

  @Test
  void shouldReadTheMessagesOfAMemberWithoutIncarnationsAsIncarnationZero() {
    // when
    final PollRequest poll = read(POLL_REQUEST);
    final PollResponse pollResponse = read(POLL_RESPONSE);
    final VoteRequest vote = read(VOTE_REQUEST);
    final VoteResponse voteResponse = read(VOTE_RESPONSE);
    final VersionedAppendRequest append = read(APPEND_REQUEST);
    final AppendResponse appendResponse = read(APPEND_RESPONSE);
    final ConfigureResponse configureResponse = read(CONFIGURE_RESPONSE);
    final InstallResponse installResponse = read(INSTALL_RESPONSE);

    // then the messages are what was written, with incarnation 0
    assertThat(poll.term()).isEqualTo(3);
    assertThat(pollResponse.accepted()).isTrue();
    assertThat(vote.lastLogIndex()).isEqualTo(7);
    assertThat(voteResponse.voted()).isTrue();
    assertThat(append.commitIndex()).isEqualTo(5);
    assertThat(appendResponse.lastLogIndex()).isEqualTo(7);
    assertThat(installResponse.preferredChunkSize()).isEqualTo(1024);
    assertThat(poll.incarnation()).isZero();
    assertThat(pollResponse.incarnation()).isZero();
    assertThat(vote.incarnation()).isZero();
    assertThat(voteResponse.incarnation()).isZero();
    assertThat(append.incarnation()).isZero();
    assertThat(appendResponse.incarnation()).isZero();
    assertThat(configureResponse.incarnation()).isZero();
    assertThat(installResponse.incarnation()).isZero();
  }

  @Test
  void shouldCarryTheIncarnationOfTheSender() {
    // given
    final var poll = new PollRequest(3, "1", 7, 2);
    poll.stampIncarnation(4);
    final var pollResponse = new PollResponse(Status.OK, null, 3, true);
    pollResponse.stampIncarnation(5);
    final var vote = new VoteRequest(3, "1", 7, 2);
    vote.stampIncarnation(6);
    final var voteResponse = new VoteResponse(Status.OK, null, 3, true);
    voteResponse.stampIncarnation(7);
    final var append = new VersionedAppendRequest(2, 3, "1", 6, 2, new ArrayList<>(), 5);
    append.stampIncarnation(8);
    final var appendResponse = new AppendResponse(Status.OK, null, 3, true, 7, 0, 0);
    appendResponse.stampIncarnation(9);
    final var configureResponse = new ConfigureResponse(Status.OK, null);
    configureResponse.stampIncarnation(10);
    final var installResponse = new InstallResponse(Status.OK, null, 1024, false);
    installResponse.stampIncarnation(11);
    final var configure =
        ConfigureRequest.builder()
            .withTerm(3)
            .withLeader(MemberId.from("1"))
            .withIndex(4)
            .withTime(5)
            .withNewMembers(new ArrayList<>())
            .withOldMembers(new ArrayList<>())
            .build();
    configure.stampIncarnation(12);
    final var install =
        InstallRequest.builder()
            .withCurrentTerm(3)
            .withLeader(MemberId.from("1"))
            .withIndex(4)
            .withTerm(2)
            .withVersion(1)
            .withData(ByteBuffer.wrap(new byte[] {1}))
            .withChunkId(ByteBuffer.wrap(new byte[] {2}))
            .withInitial(true)
            .withComplete(true)
            .build();
    install.stampIncarnation(13);

    // when
    final PollRequest pollRead = roundTrip(poll);
    final PollResponse pollResponseRead = roundTrip(pollResponse);
    final VoteRequest voteRead = roundTrip(vote);
    final VoteResponse voteResponseRead = roundTrip(voteResponse);
    final VersionedAppendRequest appendRead = roundTrip(append);
    final AppendResponse appendResponseRead = roundTrip(appendResponse);
    final ConfigureResponse configureResponseRead = roundTrip(configureResponse);
    final InstallResponse installResponseRead = roundTrip(installResponse);
    final ConfigureRequest configureRead = roundTrip(configure);
    final InstallRequest installRead = roundTrip(install);

    // then
    assertThat(pollRead.incarnation()).isEqualTo(4);
    assertThat(pollResponseRead.incarnation()).isEqualTo(5);
    assertThat(voteRead.incarnation()).isEqualTo(6);
    assertThat(voteResponseRead.incarnation()).isEqualTo(7);
    assertThat(appendRead.incarnation()).isEqualTo(8);
    assertThat(appendResponseRead.incarnation()).isEqualTo(9);
    assertThat(configureResponseRead.incarnation()).isEqualTo(10);
    assertThat(installResponseRead.incarnation()).isEqualTo(11);
    assertThat(configureRead.incarnation()).isEqualTo(12);
    assertThat(installRead.incarnation()).isEqualTo(13);
    assertThat(pollResponseRead.term()).isEqualTo(3);
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, Long.MIN_VALUE, Long.MAX_VALUE})
  void shouldKeepTheReceivedMarkerLocalWhenForwardingAJoin(final long incarnation) {
    // given
    final var member =
        new DefaultRaftMember(MemberId.from("east_1"), Type.PASSIVE, Instant.now(), incarnation);
    final var join = JoinRequest.builder().withJoiningMember(member).build();
    join.stampIncarnation(incarnation);
    final var original = RaftNamespaces.RAFT_PROTOCOL.serialize(join);

    // when
    join.markReceived();
    final var forwarded = RaftNamespaces.RAFT_PROTOCOL.serialize(join);
    final JoinRequest decoded = RaftNamespaces.RAFT_PROTOCOL.deserialize(forwarded);

    // then
    assertThat(forwarded).isEqualTo(original);
    assertThat(decoded.isReceived()).isFalse();
    assertThat(decoded.from()).isEqualTo(member.memberId());
    assertThat(decoded.incarnation()).isEqualTo(incarnation);
  }

  @Test
  void shouldLetAMemberWithoutIncarnationsReadTheMessagesThatCarryOne() {
    // given a writer that knows incarnations, and a reader whose messages do not have the field,
    // with the same serializer settings and registration ids as the Raft protocol
    final var writer = namespace(VoteRequest.class, VoteResponse.class);
    final var reader =
        namespace(VoteRequestWithoutIncarnation.class, VoteResponseWithoutIncarnation.class);
    final var vote = new VoteRequest(3, "1", 7, 2);
    vote.stampIncarnation(6);
    final var voteResponse = new VoteResponse(Status.OK, null, 3, true);
    voteResponse.stampIncarnation(7);

    // when
    final VoteRequestWithoutIncarnation voteRead = reader.deserialize(writer.serialize(vote));
    final VoteResponseWithoutIncarnation voteResponseRead =
        reader.deserialize(writer.serialize(voteResponse));

    // then the reader skips the incarnation, and reads every other field
    assertThat(voteRead.term).isEqualTo(3);
    assertThat(voteRead.candidate).isEqualTo("1");
    assertThat(voteRead.lastLogIndex).isEqualTo(7);
    assertThat(voteRead.lastLogTerm).isEqualTo(2);
    assertThat(voteResponseRead.status).isEqualTo(Status.OK);
    assertThat(voteResponseRead.term).isEqualTo(3);
    assertThat(voteResponseRead.voted).isTrue();
  }

  private static Namespace namespace(final Class<?> request, final Class<?> response) {
    return new Namespace.Builder()
        .register(Namespaces.BASIC)
        .nextId(Namespaces.BEGIN_USER_CUSTOM_ID)
        .register(Status.class)
        .register(RaftError.class)
        .register(RaftError.Type.class)
        .register(request)
        .register(response)
        .build();
  }

  private static <T> T read(final String hex) {
    return RaftNamespaces.RAFT_PROTOCOL.deserialize(HexFormat.of().parseHex(hex));
  }

  private static <T> T roundTrip(final T message) {
    return RaftNamespaces.RAFT_PROTOCOL.deserialize(
        RaftNamespaces.RAFT_PROTOCOL.serialize(message));
  }

  /** A vote request as a member that does not know incarnations has it. */
  private static final class VoteRequestWithoutIncarnation {
    private long term;
    private String candidate;
    private long lastLogIndex;
    private long lastLogTerm;
  }

  /** A vote response as a member that does not know incarnations has it. */
  private static final class VoteResponseWithoutIncarnation {
    private Status status;
    private RaftError error;
    private long term;
    private boolean voted;
  }
}
