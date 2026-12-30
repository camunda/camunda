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
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.protocol.AbstractRaftRequest;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.RaftServerProtocol;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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

  // Discover sends from the interface so a new request cannot silently bypass stamping.
  static Stream<Method> sends() {
    return Arrays.stream(RaftServerProtocol.class.getMethods())
        .filter(method -> method.getReturnType() == CompletableFuture.class);
  }

  @ParameterizedTest
  @MethodSource("sends")
  void shouldStampEveryLocalRequestBeforeItReachesTheTransport(final Method send) throws Exception {
    // given
    final var requestType = send.getParameterTypes()[1].asSubclass(AbstractRaftRequest.class);
    final var request = mock(requestType, CALLS_REAL_METHODS);
    doReturn(local).when(request).from();
    final var reply = new CompletableFuture<>();
    final var delegate =
        mock(
            RaftServerProtocol.class,
            invocation -> {
              assertThat(invocation.getMethod()).isEqualTo(send);
              assertThat(invocation.getArguments()).containsExactly(other, request);
              assertThat(request.incarnation()).isEqualTo(LOCAL_INCARNATION);
              return reply;
            });
    final var sender = new IncarnationStampingProtocol(delegate, local, () -> LOCAL_INCARNATION);

    // when
    final var result = send.invoke(sender, other, request);

    // then
    assertThat(result).isSameAs(reply);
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

  @ParameterizedTest
  @ValueSource(longs = {0L, OTHER_INCARNATION})
  void shouldStampTheIncarnationThatThisServerHasWhenItSends(final long currentIncarnation) {
    // given a local request sent before and after the incarnation changes
    final var incarnation = new AtomicLong(LOCAL_INCARNATION);
    final var stamping = new IncarnationStampingProtocol(transport, local, incarnation::get);
    final var poll =
        PollRequest.builder()
            .withTerm(1)
            .withCandidate(local)
            .withLastLogIndex(0)
            .withLastLogTerm(0)
            .build();
    stamping.poll(other, poll);
    assertThat(poll.incarnation()).isEqualTo(LOCAL_INCARNATION);

    // when
    incarnation.set(currentIncarnation);
    stamping.poll(other, poll);

    // then
    assertThat(poll.incarnation()).isEqualTo(currentIncarnation);
  }
}
