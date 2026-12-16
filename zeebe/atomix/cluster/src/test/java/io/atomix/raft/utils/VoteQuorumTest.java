/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.utils;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.utils.VoteQuorum.VoteErrorStatus;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

final class VoteQuorumTest {
  @Nested
  final class SimpleVoteQuorumTest {

    @Test
    void shouldWaitWith1OutOf3() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));

      // then
      verifyNoInteractions(callback);
    }

    @Test
    void shouldNotCountTheVoteOfAnotherIncarnationOfAMember() {
      // given a quorum for incarnation 0 of member 2
      final Consumer<Boolean> callback = mock();
      final var quorum =
          SimpleVoteQuorum.ofMembers(
              callback,
              List.of(
                  new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now(), 0),
                  new DefaultRaftMember(MemberId.from("2"), Type.ACTIVE, Instant.now(), 0),
                  new DefaultRaftMember(MemberId.from("3"), Type.ACTIVE, Instant.now(), 0)));

      // when the incarnation 1 of member 2 and member 1 vote
      quorum.succeed(MemberId.from("1"), 0);
      quorum.succeed(MemberId.from("2"), 1);

      // then the vote of member 2 is not one of the quorum, which still waits for member 3
      verifyNoInteractions(callback);
      quorum.succeed(MemberId.from("3"), 0);
      verify(callback, only()).accept(true);
    }

    @Test
    void shouldLoseTheElectionWhenAQuorumVotesAsOtherIncarnations() {
      // given a quorum for incarnation 0 of each member
      final Consumer<Boolean> callback = mock();
      final var quorum =
          SimpleVoteQuorum.ofMembers(
              callback,
              List.of(
                  new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now(), 0),
                  new DefaultRaftMember(MemberId.from("2"), Type.ACTIVE, Instant.now(), 0),
                  new DefaultRaftMember(MemberId.from("3"), Type.ACTIVE, Instant.now(), 0)));

      // when two of the three members vote as incarnation 1
      quorum.succeed(MemberId.from("2"), 1);
      quorum.succeed(MemberId.from("3"), 1);

      // then their votes count as rejections, which decide the election
      verify(callback, only()).accept(false);
    }

    @Test
    void shouldSucceedWith2OutOf3() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("2"));

      // then
      verify(callback, only()).accept(true);
    }

    @Test
    void shouldIgnoreDuplicates() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("1"));

      // then
      verifyNoInteractions(callback);
    }

    @Test
    void shouldIgnoreUnknown() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("5"));
      quorum.succeed(new MemberId("6"));

      // then
      verifyNoInteractions(callback);
    }

    @Test
    void shouldOnlySucceedOnce() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("2"));
      quorum.succeed(new MemberId("3"));

      // then
      verify(callback, only()).accept(true);
    }

    @Test
    void shouldFail() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.fail(new MemberId("1"), VoteErrorStatus.UNKNOWN);
      quorum.fail(new MemberId("2"), VoteErrorStatus.UNKNOWN);

      // then
      verify(callback, only()).accept(false);
    }

    @Test
    void shouldNotRecoverFromFail() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new SimpleVoteQuorum(
              callback, Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.fail(new MemberId("1"), VoteErrorStatus.UNKNOWN);
      quorum.fail(new MemberId("2"), VoteErrorStatus.UNKNOWN);
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("2"));

      // then
      verify(callback, only()).accept(false);
    }
  }

  @Nested
  final class JointConsensus {
    @Test
    void shouldSucceedWithOverlappingMembers() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new JointConsensusVoteQuorum(
              callback,
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("4")),
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("2"));

      // then
      verify(callback, only()).accept(true);
    }

    @Test
    void shouldSucceedWithDisjointMembers() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new JointConsensusVoteQuorum(
              callback,
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")),
              Set.of(MemberId.from("4"), MemberId.from("5"), MemberId.from("6")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("2"));
      quorum.succeed(new MemberId("4"));
      quorum.succeed(new MemberId("5"));

      // then
      verify(callback, only()).accept(true);
    }

    @Test
    void shouldWaitWithQuorumOfOldMembers() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new JointConsensusVoteQuorum(
              callback,
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("4")),
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("4"));

      // then
      verifyNoInteractions(callback);
    }

    @Test
    void shouldWaitWithQuorumOfNewMembers() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new JointConsensusVoteQuorum(
              callback,
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("4")),
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("3"));

      // then
      verifyNoInteractions(callback);
    }

    @Test
    void shouldFailOnPartialFailure() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new JointConsensusVoteQuorum(
              callback,
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("4")),
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.fail(new MemberId("1"), VoteErrorStatus.UNKNOWN);
      quorum.fail(new MemberId("4"), VoteErrorStatus.UNKNOWN);

      // then
      verify(callback, only()).accept(false);
    }

    @Test
    void shouldNotRecoverFromFailure() {
      // given
      final Consumer<Boolean> callback = mock();

      final var quorum =
          new JointConsensusVoteQuorum(
              callback,
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("4")),
              Set.of(MemberId.from("1"), MemberId.from("2"), MemberId.from("3")));

      // when
      quorum.fail(new MemberId("1"), VoteErrorStatus.UNKNOWN);
      quorum.fail(new MemberId("4"), VoteErrorStatus.UNKNOWN);
      quorum.succeed(new MemberId("1"));
      quorum.succeed(new MemberId("2"));
      quorum.succeed(new MemberId("3"));

      // then
      verify(callback, only()).accept(false);
    }
  }
}
