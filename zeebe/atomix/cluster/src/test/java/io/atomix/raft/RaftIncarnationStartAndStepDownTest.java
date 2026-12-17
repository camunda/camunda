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
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.storage.system.Configuration;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RaftIncarnationStartAndStepDownTest {

  private static final Duration QUORUM_TIMEOUT = Duration.ofMillis(400);

  private ControllableRaftContexts raft;
  @TempDir private Path directory;

  @AfterEach
  void cleanup() throws Exception {
    raft.shutdown();
  }

  @Test
  void shouldStayLeaderWhenAnswersAreLateButNoRequestFailed() throws Exception {
    // given a leader of four voters, none of which failed a request
    raft =
        new ControllableRaftContexts(
            4,
            config -> {
              config.setMaxQuorumResponseTimeout(QUORUM_TIMEOUT);
              config.setMinStepDownFailureCount(10);
            });
    raft.setup(directory, new Random(1));
    raft.tickElectionTimeout(3);
    for (int round = 0; round < 12; round++) {
      for (int member = 0; member < 4; member++) {
        deliver(member);
        raft.tickHeartbeatTimeout(member);
        raft.runUntilDone(member);
      }
    }
    final var leader = raft.getRaftContext(3);
    assertThat(leader.isLeader()).isTrue();

    // when the answers are later than the quorum timeout, and only the first one has arrived
    awaitQuorumTimeout();
    deliver(0);
    deliver(3);
    raft.tickHeartbeatTimeout(3);
    raft.runUntilDone(3);

    // then it stays the leader
    assertThat(leader.isLeader()).isTrue();
  }

  @Test
  void shouldStepDownWhenTheOldQuorumOnlyAnswersConfigureRequests() throws Exception {
    // given a leader of two voters, whose other voter answers as incarnation 7 and rejects every
    // configuration, and that does not step down for failed requests
    raft =
        new ControllableRaftContexts(
            2,
            config -> {
              config.setMaxQuorumResponseTimeout(QUORUM_TIMEOUT);
              config.setMinStepDownFailureCount(1000);
            });
    raft.setup(directory, new Random(1));
    raft.getServerProtocol(0).dropAllMessages();
    raft.tickElectionTimeout(1);
    for (int round = 0; round < 12; round++) {
      deliver(0);
      deliver(1);
      raft.tickHeartbeatTimeout(1);
      raft.runUntilDone(1);
    }
    final var leader = raft.getRaftContext(1);
    assertThat(leader.isLeader()).isTrue();
    raft.getServerProtocol(0)
        .registerConfigureHandler(
            request -> {
              final var rejection =
                  ConfigureResponse.builder()
                      .withStatus(Status.ERROR)
                      .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                      .build();
              rejection.stampIncarnation(7);
              return CompletableFuture.completedFuture(rejection);
            });

    // when a joint configuration replaces that voter by incarnation 7, so that the old voters
    // cannot form a quorum
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(MemberId.from("1"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(MemberId.from("0"), Type.PASSIVE, Instant.now(), 7));
    leader
        .getRaftRole()
        .onReconfigure(
            ReconfigureRequest.builder()
                .from("1")
                .withMembers(members)
                .withIndex(0)
                .withTerm(leader.getCluster().getConfigurationTerm())
                .build());
    raft.runUntilDone(1);
    assertThat(leader.getCluster().inJointConsensus()).isTrue();
    awaitQuorumTimeout();
    for (int round = 0; round < 5; round++) {
      deliver(0);
      deliver(1);
      raft.tickHeartbeatTimeout(1);
      raft.runUntilDone(1);
    }

    // then it steps down
    assertThat(leader.isLeader()).isFalse();
  }

  @Test
  void shouldNotGrantAVoteBeforeTheStart() throws Exception {
    // given a server that is not started, whose stored configuration has it as incarnation 7, and
    // that receives an older configuration that has it as incarnation 0
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1), List.of(0, 1));
    final var server = raft.getRaftContext(2);
    final var peerId = MemberId.from("1");
    final var serverId = MemberId.from("2");
    final var now = Instant.now();
    final var peer = new DefaultRaftMember(peerId, Type.ACTIVE, now);
    server
        .getMetaStore()
        .storeConfiguration(
            new Configuration(
                2,
                1,
                now.toEpochMilli(),
                List.of(peer, new DefaultRaftMember(serverId, Type.ACTIVE, now, 7))));
    final var sender = raft.getServerProtocol(1);
    sender.configure(
        serverId,
        ConfigureRequest.builder()
            .withTerm(1)
            .withIndex(1)
            .withTime(now.toEpochMilli())
            .withNewMembers(List.of(peer, new DefaultRaftMember(serverId, Type.ACTIVE, now)))
            .withLeader(peerId)
            .build());
    deliver(2);
    deliver(1);

    // when a candidate with a log that is up to date asks for its vote
    final var vote =
        sender.vote(
            serverId,
            VoteRequest.builder()
                .withCandidate(peerId)
                .withTerm(10)
                .withLastLogTerm(2)
                .withLastLogIndex(5)
                .build());
    deliver(2);
    deliver(1);

    // then it does not vote, as its answer would count for incarnation 0
    assertThat(vote).isCompleted();
    assertThat(vote.join().voted()).isFalse();
  }

  private void deliver(final int member) {
    raft.getServerProtocol(member).receiveAll();
    raft.runUntilDone(member);
  }

  private static void awaitQuorumTimeout() {
    final var start = System.currentTimeMillis();
    Awaitility.await()
        .until(() -> System.currentTimeMillis() - start > QUORUM_TIMEOUT.toMillis() + 50);
  }
}
