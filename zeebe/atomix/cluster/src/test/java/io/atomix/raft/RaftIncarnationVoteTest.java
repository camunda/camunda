/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.protocol.VoteResponse;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A vote is for one incarnation of the candidate: another one is another candidate. */
final class RaftIncarnationVoteTest {

  private static final MemberId CANDIDATE = MemberId.from("1");
  private static final MemberId VOTER = MemberId.from("2");
  private static final long TERM = 10;

  private ControllableRaftContexts raft;
  @TempDir private Path directory;

  @BeforeEach
  void setup() throws Exception {
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1));
  }

  @AfterEach
  void cleanup() throws Exception {
    raft.shutdown();
  }

  @Test
  void shouldNotGiveTheVoteOfATermToAnotherIncarnationOfTheCandidate() {
    // given a voter that voted for incarnation 0 of the candidate
    assertThat(vote(0).voted()).isTrue();

    // when incarnation 1 of the candidate asks for the vote of the same term
    final var response = vote(1);

    // then
    assertThat(response.voted()).isFalse();
  }

  @Test
  void shouldRepeatTheVoteForTheSameIncarnationOfTheCandidate() {
    // given
    assertThat(vote(1).voted()).isTrue();

    // when - then
    assertThat(vote(1).voted()).isTrue();
  }

  @Test
  void shouldKeepTheIncarnationOfTheVoteInTheMetaStore() {
    // when
    assertThat(vote(1).voted()).isTrue();

    // then a restart finds which incarnation of the candidate has the vote
    final var metaStore = raft.getRaftContext(2).getMetaStore();
    assertThat(metaStore.loadVote()).isEqualTo(CANDIDATE);
    assertThat(metaStore.loadVoteIncarnation()).isEqualTo(1);
  }

  private VoteResponse vote(final long incarnation) {
    final var request =
        VoteRequest.builder()
            .withCandidate(CANDIDATE)
            .withTerm(TERM)
            .withLastLogTerm(TERM)
            .withLastLogIndex(100)
            .build();
    request.stampIncarnation(incarnation);
    final var vote = raft.getServerProtocol(1).vote(VOTER, request);
    raft.getServerProtocol(2).receiveAll();
    raft.runUntilDone(2);
    raft.getServerProtocol(1).receiveAll();
    raft.runUntilDone(1);
    assertThat(vote).isCompleted();
    return vote.join();
  }
}
