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
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.system.Configuration;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A response counts for a member only if it comes from the incarnation that the configuration has
 * for the member. A member that starts again with a new incarnation, before the configuration has
 * it, is a member that cannot be reached.
 */
final class RaftIncarnationTest {
  private static final Duration LONG = Duration.ofMinutes(10);
  private final MemberId id1 = MemberId.from("1");
  private final MemberId id2 = MemberId.from("2");
  private final MemberId id3 = MemberId.from("3");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @AfterEach
  void cleanup() {
    for (final var server : servers) {
      server.shutdown().join();
    }
  }

  @Test
  void shouldStepDownWhenTheOnlyOtherVoterIsANewIncarnation() {
    // given a leader that has a quorum only with one follower, which is a new incarnation
    final var cluster = startCluster(config -> {});
    final var leader = cluster.leader();
    stop(cluster.other());
    setIncarnation(cluster.newIncarnation(), 1);

    // then it reaches no quorum of the voters of the configuration and steps down
    Awaitility.await("the leader steps down")
        .atMost(Duration.ofSeconds(30))
        .until(() -> leader.getRole() != Role.LEADER);
  }

  @Test
  void shouldStepDownWhenAJointConfigurationReplacesTheOldQuorum() {
    // given a leader whose joint configuration replaces both other voters by their incarnation 1,
    // which both followers are, so that no quorum of the old voters can ever answer
    final var cluster = startCluster(config -> {});
    final var leader = cluster.leader();
    setIncarnation(cluster.newIncarnation(), 1);
    setIncarnation(cluster.other(), 1);
    final var leaderId = leader.getContext().getCluster().getLocalMember().memberId();

    // when
    onRaftThread(
        leader,
        () -> {
          final var raftCluster = leader.getContext().getCluster();
          final var current = raftCluster.getConfiguration();
          final var replaced =
              current.newMembers().stream()
                  .map(
                      member ->
                          member.memberId().equals(leaderId)
                              ? member
                              : (RaftMember)
                                  new DefaultRaftMember(
                                      member.memberId(),
                                      member.getType(),
                                      member.getLastUpdated(),
                                      1))
                  .toList();
          raftCluster.configure(
              new Configuration(
                  current.index() + 1,
                  current.term(),
                  Instant.now().toEpochMilli(),
                  replaced,
                  current.newMembers()));
        });

    // then the joint configuration can never commit, and the leader steps down as it does when
    // the old voters do not answer at all, although the new incarnations answer every request
    Awaitility.await("the leader steps down")
        .atMost(Duration.ofSeconds(30))
        .until(() -> leader.getRole() != Role.LEADER);
  }

  @Test
  void shouldNotTakeTheTermOfANewIncarnation() {
    // given a follower that does not start elections, and a leader that has a quorum without it
    final var cluster = startCluster(config -> config.setMaxQuorumResponseTimeout(LONG));
    final var leader = cluster.leader();
    final var follower = cluster.newIncarnation();
    final var term = onRaftThread(leader, () -> leader.getContext().getTerm());
    setIncarnation(follower, 1);

    // when that follower has a greater term, which it reports in its answers to the leader
    onRaftThread(follower, () -> follower.getContext().setTerm(term + 10));

    // then the leader keeps its term and its leadership
    Awaitility.await("the leader was answered a number of times")
        .during(Duration.ofSeconds(2))
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                leader.getRole() == Role.LEADER
                    && onRaftThread(leader, () -> leader.getContext().getTerm()) == term);
  }

  @Test
  void shouldTakeTheGreaterTermOfTheIncarnationOfTheConfiguration() {
    // given the same, with the follower being the incarnation of the configuration
    final var cluster = startCluster(config -> {});
    final var leader = cluster.leader();
    final var term = onRaftThread(leader, () -> leader.getContext().getTerm());

    // when the follower has a greater term
    onRaftThread(
        cluster.newIncarnation(), () -> cluster.newIncarnation().getContext().setTerm(term + 10));

    // then the leader takes over that term, which the test above rules out for a new incarnation
    Awaitility.await("the leader sees the greater term")
        .atMost(Duration.ofSeconds(10))
        .until(() -> onRaftThread(leader, () -> leader.getContext().getTerm()) > term);
  }

  @Test
  void shouldNotElectALeaderOnTheVoteOfANewIncarnation() {
    // given the leader stopped, and one of the two voters left a new incarnation
    final var cluster = startCluster(config -> {});
    final var newIncarnation = cluster.newIncarnation();
    final var other = cluster.other();
    setIncarnation(newIncarnation, 1);
    stop(cluster.leader());

    // then the other voter does not become the leader on the polls and votes of the new
    // incarnation, which do not count for the member of the configuration
    Awaitility.await("the other voter does not lead")
        .during(Duration.ofSeconds(3))
        .atMost(Duration.ofSeconds(10))
        .until(() -> other.getRole() != Role.LEADER);

    // and it leads when the member answers as the incarnation of the configuration again
    setIncarnation(newIncarnation, 0);
    Awaitility.await("a leader is elected")
        .atMost(Duration.ofSeconds(30))
        .until(() -> leaderOf(newIncarnation, other).isPresent());
  }

  @Test
  void shouldNotElectASingleVoterThatIsAnotherIncarnationOfTheMemberOfTheConfiguration() {
    // given a single voter that is incarnation 1, while its configuration has incarnation 0
    final var server = createServer(id1, config -> {});
    setIncarnation(server, 1);
    final var bootstrap = server.bootstrap(id1);

    // then it does not elect itself, which a single voter does without asking for votes
    Awaitility.await("the server does not lead")
        .during(Duration.ofSeconds(3))
        .atMost(Duration.ofSeconds(10))
        .until(() -> !server.isLeader());

    // and it leads once it is the incarnation of the configuration
    setIncarnation(server, 0);
    Awaitility.await("the server leads").atMost(Duration.ofSeconds(30)).until(server::isLeader);
    assertThat(bootstrap).succeedsWithin(Duration.ofSeconds(10));
  }

  /**
   * Starts three voters. Server 1 never starts an election, so it is a follower that does not
   * disturb the others, and the leader is server 2 or 3.
   */
  private Cluster startCluster(final Consumer<RaftPartitionConfig> configCustomizer) {
    final var s1 =
        createServer(id1, config -> config.setElectionTimeout(Duration.ofHours(1)), id2, id3);
    final var s2 = createServer(id2, configCustomizer, id1, id3);
    final var s3 = createServer(id3, configCustomizer, id1, id2);
    CompletableFuture.allOf(
            s1.bootstrap(id1, id2, id3), s2.bootstrap(id1, id2, id3), s3.bootstrap(id1, id2, id3))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    final var leader =
        Awaitility.await("a leader is elected")
            .until(() -> leaderOf(s2, s3), Optional::isPresent)
            .orElseThrow();
    // wait until server 1 follows the leader
    Awaitility.await("server 1 follows the leader")
        .until(() -> s1.getContext().getLeader() != null);
    return new Cluster(leader, s1, leader == s2 ? s3 : s2);
  }

  private RaftServer createServer(
      final MemberId id,
      final Consumer<RaftPartitionConfig> configCustomizer,
      final MemberId... others) {
    final var storage =
        RaftStorage.builder(meterRegistry)
            .withDirectory(tmp.resolve(id.id()).toFile())
            .withSnapshotStore(new TestSnapshotStore(new AtomicReference<>()))
            .withMaxSegmentSize(1024 * 10)
            .build();
    final var partitionConfig =
        new RaftPartitionConfig()
            .setElectionTimeout(Duration.ofMillis(500))
            .setHeartbeatInterval(Duration.ofMillis(100));
    configCustomizer.accept(partitionConfig);
    final var server =
        RaftServer.builder(id)
            .withMembershipService(StaticClusterMembershipService.of(id, others))
            .withProtocol(protocolFactory.newServerProtocol(id))
            .withStorage(storage)
            .withPartitionConfig(partitionConfig)
            .withMeterRegistry(meterRegistry)
            .build();
    servers.add(server);
    return server;
  }

  private void stop(final RaftServer server) {
    server.shutdown().join();
    servers.remove(server);
  }

  private static void setIncarnation(final RaftServer server, final long incarnation) {
    onRaftThread(
        server,
        () -> {
          server.getContext().getCluster().setLocalIncarnation(incarnation);
          return null;
        });
  }

  private static Optional<RaftServer> leaderOf(final RaftServer... servers) {
    return Arrays.stream(servers).filter(RaftServer::isLeader).findAny();
  }

  private static void onRaftThread(final RaftServer server, final Runnable runnable) {
    onRaftThread(
        server,
        () -> {
          runnable.run();
          return null;
        });
  }

  private static <T> T onRaftThread(final RaftServer server, final Supplier<T> supplier) {
    final var result = new CompletableFuture<T>();
    server
        .getContext()
        .getThreadContext()
        .execute(
            () -> {
              try {
                result.complete(supplier.get());
              } catch (final Exception e) {
                result.completeExceptionally(e);
              }
            });
    return result.orTimeout(5, TimeUnit.SECONDS).join();
  }

  /**
   * @param newIncarnation the follower that does not start elections
   * @param other the follower that can
   */
  private record Cluster(RaftServer leader, RaftServer newIncarnation, RaftServer other) {}
}
