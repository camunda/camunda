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
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.storage.system.MetaStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class RaftIncarnationStartAndStepDownTest {

  private static final Duration QUORUM_TIMEOUT = Duration.ofMillis(400);
  private static final MemberId PEER = MemberId.from("1");
  private static final MemberId SERVER = MemberId.from("2");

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
    // given a server that is not started, and that received an older configuration
    final var server = serverWithData(7L, 0, null);
    final var sender = raft.getServerProtocol(1);
    sender.configure(SERVER, olderConfiguration());
    deliver(2);
    deliver(1);

    // when a candidate with a log that is up to date asks for its vote
    final var vote = sender.vote(SERVER, voteRequest(10));
    deliver(2);
    deliver(1);

    // then it does not vote
    assertThat(vote).isCompleted();
    assertThat(vote.join().voted()).isFalse();
    assertThat(server.getTerm()).isZero();
  }

  @Test
  void shouldNotActOnAFencedNoticeBeforeTheStart() throws Exception {
    // given a server of the system partition without data, which is not started: it has no
    // incarnation yet, and answers as 0 until its start gives it one
    raft = new ControllableRaftContexts(3, config -> config.setSystemPartition(true));
    raft.setup(directory, new Random(1), List.of(0, 1));
    final var server = raft.getRaftContext(2);

    // when the leader sends the notice that incarnation 0 of the member is fenced
    final var now = Instant.now();
    final var notice =
        raft.getServerProtocol(1)
            .configure(
                SERVER,
                ConfigureRequest.builder()
                    .withTerm(1)
                    .withIndex(1)
                    .withTime(now.toEpochMilli())
                    .withNewMembers(List.of(new DefaultRaftMember(PEER, Type.ACTIVE, now)))
                    .withFenced(List.of(new FencedMember(SERVER, 0L)))
                    .withLeader(PEER)
                    .withCommitted(true)
                    .build());
    deliver(2);
    deliver(1);

    // then the server rejects it, and is not fenced as an incarnation that it may not be
    assertThat(notice).isCompleted();
    assertThat(notice.join().status()).isEqualTo(Status.ERROR);
    assertThat(server.isFenced()).isFalse();
  }

  @Test
  void shouldNotRepeatAVoteBeforeTheStart() throws Exception {
    // given a server that is not started, and that voted for the candidate in term 10
    serverWithData(7L, 10, PEER);
    final var sender = raft.getServerProtocol(1);
    sender.configure(SERVER, olderConfiguration());
    deliver(2);
    deliver(1);

    // when the candidate asks for its vote again
    final var vote = sender.vote(SERVER, voteRequest(10));
    deliver(2);
    deliver(1);

    // then it does not answer with the vote, which would count for the incarnation of the older
    // configuration
    assertThat(vote).isCompleted();
    assertThat(vote.join().voted()).isFalse();
  }

  @Test
  void shouldNotBecomeLeaderBeforeTheStart() throws Exception {
    // given a server that is not started, and that received an older configuration
    final var server = serverWithData(7L, 0, null);
    raft.getServerProtocol(1).configure(SERVER, olderConfiguration());
    deliver(2);
    deliver(1);

    // when its election timeout fires
    for (int round = 0; round < 5; round++) {
      raft.tickElectionTimeout(2);
      deliver(2);
      deliver(1);
    }

    // then it has not applied the configuration, and it is not a candidate
    assertThat(server.getRaftRole().role()).isEqualTo(RaftServer.Role.INACTIVE);
    assertThat(server.getCluster().getConfiguration()).isNull();
    assertThat(server.getTerm()).isZero();
  }

  @Test
  void shouldNotAcknowledgeAnAppendBeforeTheStart() throws Exception {
    // given a server that is not started, and that received an older configuration
    serverWithData(7L, 0, null);
    final var sender = raft.getServerProtocol(1);
    sender.configure(SERVER, olderConfiguration());
    deliver(2);
    deliver(1);

    // when a leader sends an append that matches its log
    final var append =
        sender.append(
            SERVER,
            VersionedAppendRequest.builder()
                .withTerm(1)
                .withLeader(PEER)
                .withPrevLogIndex(0)
                .withPrevLogTerm(0)
                .withEntries(List.of())
                .withCommitIndex(0)
                .build());
    deliver(2);
    deliver(1);

    // then it does not acknowledge it
    assertThat(append).isCompleted();
    assertThat(append.join().status()).isEqualTo(Status.ERROR);
    assertThat(append.join().succeeded()).isFalse();
  }

  @Test
  void shouldStartAsTheIncarnationOfItsData() throws Exception {
    // given a server with the data of incarnation 7
    final var server = serverWithData(7L, 0, null);

    // when it starts
    start(server);

    // then
    assertThat(server.getLocalIncarnation()).isEqualTo(7);
    assertThat(server.getMetaStore().loadIncarnation()).hasValue(7);
  }

  @Test
  void shouldStoreIncarnationZeroWhenItStartsWithoutData() throws Exception {
    // given
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1), List.of(0, 1));
    final var server = raft.getRaftContext(2);
    assertThat(server.getMetaStore().loadIncarnation()).isEmpty();

    // when
    start(server);

    // then
    assertThat(server.getLocalIncarnation()).isZero();
    assertThat(server.getMetaStore().loadIncarnation()).hasValue(0);
  }

  @Test
  void shouldKeepItsIncarnationWhenTheStoredConfigurationHasItsReplacement() throws Exception {
    // given a server that is incarnation 0, and that stored the configuration that replaces it by
    // incarnation 7
    final var server = serverWithData(0L, 0, null, storedConfiguration(7));

    // when it starts
    start(server);

    // then it is not the replacement
    assertThat(server.getLocalIncarnation()).isZero();
    assertThat(server.getMetaStore().loadIncarnation()).hasValue(0);
  }

  @Test
  void shouldStartAsIncarnationZeroWhenItsDataHasNone() throws Exception {
    // given the data of a version that did not store the incarnation, in which every member is
    // incarnation 0
    final var server = serverWithData(null, 0, null, storedConfiguration(0));

    // when it starts
    start(server);

    // then
    assertThat(server.getLocalIncarnation()).isZero();
    assertThat(server.getMetaStore().loadIncarnation()).hasValue(0);
  }

  @Test
  void shouldKeepItsIncarnationWhenAConfigurationHasAnotherOne() throws Exception {
    // given a started server that is incarnation 7
    final var server = serverWithData(7L, 0, null);
    start(server);

    // when it receives a configuration that has it as incarnation 0
    raft.getServerProtocol(1).configure(SERVER, olderConfiguration());
    deliver(2);
    deliver(1);

    // then
    assertThat(server.getCluster().getConfiguration().index()).isOne();
    assertThat(server.getLocalIncarnation()).isEqualTo(7);
    assertThat(server.getMetaStore().loadIncarnation()).hasValue(7);
  }

  @Test
  void shouldStepDownWhenTheOtherVoterIsAnotherIncarnationThatIsNotStarted() throws Exception {
    // given a leader, and a server with the data of incarnation 7 that is not started
    storeIncarnation(1, 7);
    raft =
        new ControllableRaftContexts(
            2,
            config -> {
              config.setMaxQuorumResponseTimeout(QUORUM_TIMEOUT);
              config.setMinStepDownFailureCount(3);
            });
    raft.setup(directory, new Random(1), List.of(0));
    final var leader = raft.getRaftContext(0);
    assertThat(leader.isLeader()).isTrue();

    // when a configuration makes incarnation 0 of that member a voter, and the server rejects
    // every request because it is not started
    final var now = Instant.now();
    leader
        .getRaftRole()
        .onReconfigure(
            ReconfigureRequest.builder()
                .from("0")
                .withMembers(
                    List.<RaftMember>of(
                        new DefaultRaftMember(MemberId.from("0"), Type.ACTIVE, now),
                        new DefaultRaftMember(PEER, Type.ACTIVE, now)))
                .withIndex(0)
                .withTerm(leader.getCluster().getConfigurationTerm())
                .build());
    raft.runUntilDone(0);
    awaitQuorumTimeout();
    for (int round = 0; round < 20 && leader.isLeader(); round++) {
      deliver(1);
      deliver(0);
      raft.tickHeartbeatTimeout(0);
      raft.runUntilDone(0);
    }

    // then its rejections do not count as contact with incarnation 0, and the leader steps down
    assertThat(raft.getRaftContext(1).getCluster().isStarted()).isFalse();
    assertThat(leader.isLeader()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, 7L})
  void shouldJoinAsTheIncarnationOfItsData(final long incarnation) throws Exception {
    // given a leader, and a server with the data of the incarnation
    storeIncarnation(1, incarnation);
    raft = new ControllableRaftContexts(2);
    raft.setup(directory, new Random(1), List.of(0));
    final var leader = raft.getRaftContext(0);
    final var joining = raft.getRaftContext(1);

    // when
    final var joined = joining.getCluster().join(Type.ACTIVE, List.of(MemberId.from("0")));
    raft.runUntilDone(1);
    for (int round = 0; round < 25 && !joined.isDone(); round++) {
      deliver(0);
      deliver(1);
      raft.tickHeartbeatTimeout(0);
      raft.runUntilDone(0);
    }

    // then the leader has it as that incarnation, so its answers count and the join completes
    assertThat(leader.getCluster().getExpectedIncarnation(PEER)).hasValue(incarnation);
    assertThat(joined).isCompleted();
  }

  /** Gives the directory of the member an incarnation, before its server is created. */
  private void storeIncarnation(final int member, final long incarnation) throws Exception {
    final var registry = new SimpleMeterRegistry();
    final var storage =
        RaftStorage.builder(registry)
            .withDirectory(directory.resolve(String.valueOf(member)).toFile())
            .build();
    try (final var metaStore = new MetaStore(storage, registry)) {
      metaStore.storeIncarnation(incarnation);
    }
  }

  /**
   * Returns server 2, not started, of a cluster in which the servers 0 and 1 are started. Its
   * directory has the given values before the server is created, like after a restart.
   */
  private RaftContext serverWithData(
      final Long incarnation, final long term, final MemberId votedFor) throws Exception {
    return serverWithData(incarnation, term, votedFor, null);
  }

  private RaftContext serverWithData(
      final Long incarnation,
      final long term,
      final MemberId votedFor,
      final Configuration configuration)
      throws Exception {
    final var registry = new SimpleMeterRegistry();
    final var storage =
        RaftStorage.builder(registry).withDirectory(directory.resolve("2").toFile()).build();
    try (final var metaStore = new MetaStore(storage, registry)) {
      if (incarnation != null) {
        metaStore.storeIncarnation(incarnation);
      }
      metaStore.storeTerm(term);
      metaStore.storeVote(votedFor, 0);
      if (configuration != null) {
        metaStore.storeConfiguration(configuration);
      }
    }
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1), List.of(0, 1));
    return raft.getRaftContext(2);
  }

  private void start(final RaftContext server) {
    final var started = server.getCluster().bootstrap(List.of(MemberId.from("0"), PEER, SERVER));
    raft.runUntilDone(2);
    assertThat(started).isCompleted();
  }

  private static Configuration storedConfiguration(final long incarnation) {
    final var now = Instant.now();
    return new Configuration(
        2,
        1,
        now.toEpochMilli(),
        List.of(
            new DefaultRaftMember(PEER, Type.ACTIVE, now),
            new DefaultRaftMember(SERVER, Type.ACTIVE, now, incarnation)));
  }

  /** A configuration that has the server as incarnation 0. */
  private static ConfigureRequest olderConfiguration() {
    final var now = Instant.now();
    return ConfigureRequest.builder()
        .withTerm(1)
        .withIndex(1)
        .withTime(now.toEpochMilli())
        .withNewMembers(
            List.of(
                new DefaultRaftMember(PEER, Type.ACTIVE, now),
                new DefaultRaftMember(SERVER, Type.ACTIVE, now)))
        .withLeader(PEER)
        .build();
  }

  private static VoteRequest voteRequest(final long term) {
    return VoteRequest.builder()
        .withCandidate(PEER)
        .withTerm(term)
        .withLastLogTerm(2)
        .withLastLogIndex(5)
        .build();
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
