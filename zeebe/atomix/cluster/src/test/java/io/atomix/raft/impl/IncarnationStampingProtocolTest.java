/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.RaftServerProtocol;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Senders do not stamp their requests themselves, so the protocol of the server must stamp each
 * request that the server sends, and must leave a request that it forwards for another member as
 * that member stamped it: the receiver checks the incarnation of the original sender.
 */
@NullMarked
final class IncarnationStampingProtocolTest {

  private static final long LOCAL_INCARNATION = 0x3E91C4D27A0B58F6L;
  private static final long OTHER_INCARNATION = 0x6D07A2F9B4E1C385L;

  private final MemberId local = MemberId.from("1");
  private final MemberId other = MemberId.from("2");
  private final RaftServerProtocol transport = mock(RaftServerProtocol.class);
  private final IncarnationStampingProtocol protocol =
      new IncarnationStampingProtocol(transport, local, () -> LOCAL_INCARNATION);

  @Test
  void shouldStampTheIncarnationOfThisServerOnARequestThatItSends() {
    // given
    final var poll =
        PollRequest.builder()
            .withTerm(1)
            .withCandidate(local)
            .withLastLogIndex(0)
            .withLastLogTerm(0)
            .build();

    // when
    protocol.poll(other, poll);

    // then
    verify(transport).poll(other, poll);
    assertThat(poll.incarnation()).isEqualTo(LOCAL_INCARNATION);
  }

  @Test
  void shouldKeepTheIncarnationOfTheSenderOnARequestThatItForwards() {
    // given a join of another member, as that member stamped it
    final var leader = MemberId.from("3");
    final var join =
        JoinRequest.builder()
            .withJoiningMember(
                new DefaultRaftMember(other, Type.PASSIVE, Instant.now(), OTHER_INCARNATION))
            .build();
    join.stampIncarnation(OTHER_INCARNATION);

    // when this server forwards it to the leader
    protocol.join(leader, join);

    // then the request keeps the incarnation of the member that sent it
    verify(transport).join(eq(leader), same(join));
    assertThat(join.incarnation()).isEqualTo(OTHER_INCARNATION);
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, OTHER_INCARNATION})
  void shouldKeepTheIncarnationOfAnEarlierLifeOfThisMemberOnARequestThatItForwards(
      final long earlierIncarnation) {
    // given a join that an earlier life of this member sent, and that this server received
    final var leader = MemberId.from("3");
    final var join =
        JoinRequest.builder()
            .withJoiningMember(
                new DefaultRaftMember(local, Type.PASSIVE, Instant.now(), earlierIncarnation))
            .build();
    join.stampIncarnation(earlierIncarnation);
    join.markReceived();

    // when this server forwards it to the leader
    protocol.join(leader, join);

    // then the request keeps the incarnation of the earlier life, even if it is 0
    verify(transport).join(eq(leader), same(join));
    assertThat(join.incarnation()).isEqualTo(earlierIncarnation);
  }

  @Test
  void shouldStampTheIncarnationThatThisServerHasWhenItSends() {
    // given a server whose incarnation changes after the protocol is created
    final var incarnation = new AtomicLong(LOCAL_INCARNATION);
    final var stamping = new IncarnationStampingProtocol(transport, local, incarnation::get);
    incarnation.set(OTHER_INCARNATION);
    final var poll =
        PollRequest.builder()
            .withTerm(1)
            .withCandidate(local)
            .withLastLogIndex(0)
            .withLastLogTerm(0)
            .build();

    // when
    stamping.poll(other, poll);

    // then the request has the incarnation at the time it is sent
    assertThat(poll.incarnation()).isEqualTo(OTHER_INCARNATION);
  }
}
