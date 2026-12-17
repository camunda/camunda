/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.DefaultRaftServer;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.RaftServerProtocol;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A server that starts without a configuration could be a voter in the configuration of the
 * cluster, with an empty log and no record of its last vote. So it takes part only after the leader
 * has made it a passive member of its own incarnation.
 */
final class RaftStartWithoutConfigurationTest {
  private static final long INCARNATION = 7;
  private final MemberId id1 = MemberId.from("1");
  private final MemberId id2 = MemberId.from("2");
  private final MemberId sender = MemberId.from("3");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @AfterEach
  void cleanup() {
    servers.forEach(server -> server.shutdown().join());
  }

  @Test
  void shouldStartInactiveWithoutAConfiguration() {
    // when
    final var server = startWithoutConfiguration(INCARNATION);

    // then
    assertThat(server.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(onRaftThread(server, () -> server.getContext().getCluster().getConfiguration()))
        .isNull();
    assertThat(server.getContext().getLocalIncarnation()).isEqualTo(INCARNATION);
  }

  @Test
  void shouldGenerateItsIncarnationAndKeepItAfterARestart() {
    // given a server without data
    final var server = createServer(id1);

    // when
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();

    // then it has an incarnation that no initial member has, and that it stored
    final var incarnation = server.getContext().getLocalIncarnation();
    assertThat(incarnation).isNotZero();
    assertThat(onRaftThread(server, () -> server.getContext().getMetaStore().loadIncarnation()))
        .hasValue(incarnation);

    // and it is the same incarnation after a restart
    stop(server);
    final var restarted = createServer(id1);
    restarted.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    assertThat(restarted.getContext().getLocalIncarnation()).isEqualTo(incarnation);
  }

  @Test
  void shouldNotVotePollOrStartAnElection() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);
    final var protocol = protocolFactory.newServerProtocol(sender);

    // when
    final var vote =
        protocol
            .vote(
                id1,
                VoteRequest.builder()
                    .withTerm(5)
                    .withCandidate(sender)
                    .withLastLogIndex(10)
                    .withLastLogTerm(5)
                    .build())
            .join();
    final var poll =
        protocol
            .poll(
                id1,
                PollRequest.builder()
                    .withTerm(5)
                    .withCandidate(sender)
                    .withLastLogIndex(10)
                    .withLastLogTerm(5)
                    .build())
            .join();

    // then neither is granted, and the server stays inactive and in its term
    assertThat(vote.status()).isEqualTo(Status.ERROR);
    assertThat(poll.status()).isEqualTo(Status.ERROR);
    Awaitility.await("the server does not start an election")
        .during(Duration.ofSeconds(2))
        .atMost(Duration.ofSeconds(10))
        .until(() -> server.getRole() == Role.INACTIVE && server.getTerm() == 0);
  }

  @Test
  void shouldRejectAConfigurationWithItAsAVoter() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when
    final var response =
        configure(
            configuration(
                List.of(member(id1, Type.ACTIVE, INCARNATION), member(id2, Type.ACTIVE, 0))));

    // then
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.incarnation()).isEqualTo(INCARNATION);
    assertStillWithoutConfiguration(server);
  }

  @Test
  void shouldRejectAConfigurationWithADifferentIncarnation() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when
    final var response =
        configure(
            configuration(
                List.of(member(id1, Type.PASSIVE, INCARNATION + 1), member(id2, Type.ACTIVE, 0))));

    // then
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.incarnation()).isEqualTo(INCARNATION);
    assertStillWithoutConfiguration(server);
  }

  @Test
  void shouldRejectAConfigurationWithoutIt() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when
    final var response = configure(configuration(List.of(member(id2, Type.ACTIVE, 0))));

    // then
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertStillWithoutConfiguration(server);
  }

  @Test
  void shouldRejectAJointConfigurationWhoseOldMembersHaveItWithADifferentIncarnation() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when it is passive of its own incarnation in the new members only
    final var response =
        configure(
            ConfigureRequest.builder()
                .withTerm(3)
                .withLeader(id2)
                .withIndex(4)
                .withConfigurationTerm(3)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(
                    List.of(member(id1, Type.PASSIVE, INCARNATION), member(id2, Type.ACTIVE, 0)))
                .withOldMembers(
                    List.of(
                        member(id1, Type.PASSIVE, INCARNATION - 1), member(id2, Type.ACTIVE, 0)))
                .build());

    // then
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertStillWithoutConfiguration(server);
  }

  @Test
  void shouldRejectAJointConfigurationWhoseOldMembersHaveItAsAVoter() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when the old members have it as an active member of its own incarnation
    final var response =
        configure(
            ConfigureRequest.builder()
                .withTerm(3)
                .withLeader(id2)
                .withIndex(4)
                .withConfigurationTerm(3)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(
                    List.of(member(id1, Type.PASSIVE, INCARNATION), member(id2, Type.ACTIVE, 0)))
                .withOldMembers(
                    List.of(member(id1, Type.ACTIVE, INCARNATION), member(id2, Type.ACTIVE, 0)))
                .build());

    // then it does not take a vote that it has no log for
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertStillWithoutConfiguration(server);
  }

  @Test
  void shouldAcceptAConfigurationWithItAsPassiveOfItsOwnIncarnationAndStoreItOnlyOnceCommitted() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when the configuration is not committed: the commit index of the server is behind its index
    final var response =
        configure(
            configuration(
                List.of(member(id1, Type.PASSIVE, INCARNATION), member(id2, Type.ACTIVE, 0))));

    // then the server is passive, but does not store a configuration that may be replaced
    assertThat(response.status()).isEqualTo(Status.OK);
    Awaitility.await("the server is passive")
        .atMost(Duration.ofSeconds(10))
        .until(() -> server.getRole() == Role.PASSIVE);
    assertThat(onRaftThread(server, () -> server.getContext().getMetaStore().loadConfiguration()))
        .isNull();

    // and after a restart, it is again a server without a configuration, of the same incarnation
    stop(server);
    final var restarted = startWithoutConfiguration(INCARNATION);
    assertStillWithoutConfiguration(restarted);
    assertThat(restarted.getContext().getLocalIncarnation()).isEqualTo(INCARNATION);
  }

  @Test
  void shouldResumeReplicationAfterRestartBeforeTheFirstLocalCommit() {
    // given the leader delivered the configuration but no log entries to the passive replica
    final var protocol = protocolFactory.newServerProtocol(id2);
    protocol.interceptDelivery(
        VersionedAppendRequest.class, (id, request) -> new CompletableFuture<>());
    final var leader = createServer(id2, protocol);
    leader.bootstrap(id2).orTimeout(10, TimeUnit.SECONDS).join();
    final var replica = startWithoutConfiguration(INCARNATION);
    final var cluster = leader.getContext().getCluster();
    final var response =
        protocolFactory
            .newServerProtocol(sender)
            .reconfigure(
                id2,
                ReconfigureRequest.builder()
                    .withIndex(onRaftThread(leader, () -> cluster.getConfiguration().index()))
                    .withTerm(onRaftThread(leader, cluster::getConfigurationTerm))
                    .withMembers(
                        List.of(
                            member(id2, Type.ACTIVE, 0), member(id1, Type.PASSIVE, INCARNATION)))
                    .from(id2.id())
                    .build())
            .orTimeout(10, TimeUnit.SECONDS)
            .join();
    assertThat(response.status()).isEqualTo(Status.OK);
    Awaitility.await()
        .until(
            () ->
                onRaftThread(leader, () -> cluster.getMemberContext(id1).getConfigIndex())
                    == response.index());
    assertThat(replica.getRole()).isEqualTo(Role.PASSIVE);
    final var term = leader.getTerm();

    // when the replica loses the provisional configuration, but keeps its incarnation
    stop(replica);
    final var restarted = createServer(id1);
    restarted.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    protocol.interceptDelivery(
        VersionedAppendRequest.class, (id, request) -> CompletableFuture.completedFuture(null));

    // then the same leader repairs the replica without another configuration change
    Awaitility.await()
        .untilAsserted(
            () -> {
              assertThat(restarted.getRole()).isEqualTo(Role.PASSIVE);
              assertThat(onRaftThread(restarted, restarted.getContext()::getCommitIndex))
                  .isGreaterThanOrEqualTo(response.index());
            });
    assertThat(leader.getTerm()).isEqualTo(term);
    assertThat(restarted.getContext().getLocalIncarnation()).isEqualTo(INCARNATION);
  }

  @Test
  void shouldCheckAConfigurationThatArrivesWhileTheServerStarts() {
    // given a protocol that delivers a configuration with the server as a voter as soon as the
    // server listens for configurations
    final var response = new AtomicReference<CompletableFuture<ConfigureResponse>>();
    final var protocol =
        new TestRaftServerProtocol(id1, new ConcurrentHashMap<>()) {
          @Override
          public void registerConfigureHandler(
              final Function<ConfigureRequest, CompletableFuture<ConfigureResponse>> handler) {
            super.registerConfigureHandler(handler);
            response.set(
                handler.apply(
                    configuration(
                        List.of(
                            member(id1, Type.ACTIVE, INCARNATION), member(id2, Type.ACTIVE, 0)))));
          }
        };
    storeIncarnation(INCARNATION);
    final var server = createServer(id1, protocol);

    // when
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();

    // then the configuration is checked like one for a server without a configuration
    assertThat(response.get()).succeedsWithin(Duration.ofSeconds(10));
    assertThat(response.get().join().status()).isEqualTo(Status.ERROR);
    assertStillWithoutConfiguration(server);
  }

  @Test
  void shouldKeepTheDirectoryInUseUntilEveryServerOfItIsShutDown() {
    // given two servers that bootstrapped on the same directory, which a bootstrap allows
    final var protocol = protocolFactory.newServerProtocol(id1);
    final var first = createServer(id1, protocol);
    final var second = createServer(id1, protocol);
    first.bootstrap(id1).orTimeout(30, TimeUnit.SECONDS).join();
    second.bootstrap(id1).orTimeout(30, TimeUnit.SECONDS).join();
    final var directory = tmp.resolve(id1.id()).toFile();

    // when the first one shuts down
    stop(first);

    // then the directory is still in use by the second one, until it shuts down too
    assertThat(DefaultRaftServer.isDirectoryInUse(directory)).isTrue();
    stop(second);
    assertThat(DefaultRaftServer.isDirectoryInUse(directory)).isFalse();
  }

  @Test
  void shouldKeepTheDirectoryOfAServerWhoseStartFailedUntilItIsShutDown() {
    // given a server whose start failed, which is still open
    final var server = createServer(id1, protocolFactory.newServerProtocol(id1));
    final var start = server.join(Type.INACTIVE, List.of(id2));
    assertThat(start).failsWithin(Duration.ofSeconds(30));
    final var directory = tmp.resolve(id1.id()).toFile();

    // then no other server can use its directory until it shuts down
    assertThat(DefaultRaftServer.isDirectoryInUse(directory)).isTrue();
    stop(server);
    assertThat(DefaultRaftServer.isDirectoryInUse(directory)).isFalse();
  }

  @Test
  void shouldAcceptAConfigurationOnlyOnceWhenItHasOne() {
    // given a server that took a configuration
    final var server = startWithoutConfiguration(INCARNATION);
    configure(
        configuration(
            List.of(member(id1, Type.PASSIVE, INCARNATION), member(id2, Type.ACTIVE, 0))));
    Awaitility.await().until(() -> server.getRole() == Role.PASSIVE);

    // when a later configuration promotes it, without the check of a server that has none
    final var response =
        configure(
            ConfigureRequest.builder()
                .withTerm(3)
                .withLeader(id2)
                .withIndex(9)
                .withConfigurationTerm(3)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(
                    List.of(member(id1, Type.ACTIVE, INCARNATION), member(id2, Type.ACTIVE, 0)))
                .build());

    // then the check of the start does not apply any more
    assertThat(response.status()).isEqualTo(Status.OK);
  }

  @Test
  void shouldFailASecondStartOnTheSameDirectoryWhileTheFirstServerIsOpen() {
    // given a server, and a broker whose other servers of the member share its protocol
    final var protocol = protocolFactory.newServerProtocol(id1);
    storeIncarnation(INCARNATION);
    final var first = createServer(id1, protocol);
    first.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();

    // when a second server starts on the same directory, without a configuration or by joining
    final var withoutConfiguration = createServer(id1, protocol);
    final var joining = createServer(id1, protocol);

    // then both fail, and the first keeps running and answering
    assertThatThrownBy(() -> withoutConfiguration.startWithoutConfiguration().join())
        .hasRootCauseInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> joining.join(Type.PASSIVE, List.of(id2)).orTimeout(5, TimeUnit.SECONDS).join())
        .hasRootCauseInstanceOf(IllegalStateException.class);
    assertThat(first.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(
            configure(
                    configuration(
                        List.of(
                            member(id1, Type.PASSIVE, INCARNATION), member(id2, Type.ACTIVE, 0))))
                .status())
        .isEqualTo(Status.OK);
    Awaitility.await("the first server took the configuration")
        .atMost(Duration.ofSeconds(10))
        .until(() -> first.getRole() == Role.PASSIVE);

    // and a start succeeds once the first server is shut down
    stop(first);
    assertThat(createServer(id1).startWithoutConfiguration().join()).isNotNull();
  }

  @Test
  void shouldNotOverwriteTheMetadataOfTheRunningServerWhenAStartIsRejected() {
    // given a running server, and a second server of its directory that read the metadata before
    // the running one stored a newer term
    final var protocol = protocolFactory.newServerProtocol(id1);
    storeIncarnation(INCARNATION);
    final var first = createServer(id1, protocol);
    first.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    final var second = createServer(id1, protocol);
    configure(
        configuration(
            List.of(member(id1, Type.PASSIVE, INCARNATION), member(id2, Type.ACTIVE, 0))));
    assertThat(onRaftThread(first, () -> first.getContext().getMetaStore().loadTerm()))
        .isEqualTo(3);

    // when the start of the second server is rejected
    assertThatThrownBy(() -> second.startWithoutConfiguration().join())
        .hasRootCauseInstanceOf(IllegalStateException.class);

    // then the stored term is still the one of the running server
    try (final var meta = storage(id1).openMetaStore()) {
      assertThat(meta.loadTerm()).isEqualTo(3);
    }
  }

  private void assertStillWithoutConfiguration(final RaftServer server) {
    assertThat(server.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(onRaftThread(server, () -> server.getContext().getCluster().getConfiguration()))
        .isNull();
    assertThat(onRaftThread(server, () -> server.getContext().getMetaStore().loadConfiguration()))
        .isNull();
  }

  private ConfigureResponse configure(final ConfigureRequest request) {
    return protocolFactory
        .newServerProtocol(sender)
        .configure(id1, request)
        .orTimeout(10, TimeUnit.SECONDS)
        .join();
  }

  private ConfigureRequest configuration(final List<RaftMember> members) {
    return ConfigureRequest.builder()
        .withTerm(3)
        .withLeader(id2)
        .withIndex(4)
        .withConfigurationTerm(3)
        .withTime(Instant.now().toEpochMilli())
        .withNewMembers(members)
        .build();
  }

  private static RaftMember member(final MemberId id, final Type type, final long incarnation) {
    return new DefaultRaftMember(id, type, Instant.now(), incarnation);
  }

  @Test
  void shouldNotVoteAfterARestartWhoseLogHasAnOlderConfigurationWithAnEarlierLifeAsVoter()
      throws Exception {
    // given a server that started without data and was made passive of its incarnation by a
    // configuration that is not committed yet
    final var server = startWithoutConfiguration(INCARNATION);
    configure(
        configuration(
            List.of(
                member(id1, Type.PASSIVE, INCARNATION),
                member(id2, Type.ACTIVE, 0),
                member(sender, Type.ACTIVE, 0))));
    Awaitility.await().until(() -> server.getRole() == Role.PASSIVE);
    stop(server);
    // and the leader had replicated the entries before that configuration, among them an older
    // configuration in which an earlier life (incarnation 5) of the member is a voter
    try (final var meta = storage(id1).openMetaStore();
        final var log = storage(id1).openLog(meta, null)) {
      log.append(new RaftLogEntry(1, new InitialEntry()));
      log.append(
          new RaftLogEntry(
              1,
              new ConfigurationEntry(
                  Instant.now().toEpochMilli(),
                  List.of(
                      member(id1, Type.ACTIVE, 5),
                      member(id2, Type.ACTIVE, 0),
                      member(sender, Type.ACTIVE, 0)))));
      log.flush();
    }

    // when it restarts, again without a stored configuration
    final var restarted = startWithoutConfiguration(INCARNATION);

    // then it must not be a voter, as it has no record of the votes of its earlier life
    final var vote =
        protocolFactory
            .newServerProtocol(sender)
            .vote(
                id1,
                VoteRequest.builder()
                    .withTerm(3)
                    .withCandidate(sender)
                    .withLastLogIndex(10)
                    .withLastLogTerm(3)
                    .build())
            .orTimeout(10, TimeUnit.SECONDS)
            .join();
    org.assertj.core.api.SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(restarted.getContext().getLocalIncarnation())
              .describedAs("incarnation after restart")
              .isNotEqualTo(5);
          softly
              .assertThat(restarted.getRole())
              .describedAs("role after restart")
              .isNotEqualTo(Role.FOLLOWER);
          softly.assertThat(vote.voted()).describedAs("vote granted").isFalse();
        });
  }

  @Test
  void shouldKeepItsIncarnationWhenTheStoredConfigurationDoesNotHaveIt() {
    // given a directory whose stored configuration no longer has the member, as it was removed
    try (final var meta = storage(id1).openMetaStore()) {
      meta.storeConfiguration(
          new io.atomix.raft.storage.system.Configuration(
              9,
              3,
              Instant.now().toEpochMilli(),
              List.of(member(id2, Type.ACTIVE, 0), member(sender, Type.ACTIVE, 0))));
    }

    // when it starts without a configuration
    final var server = startWithoutConfiguration(INCARNATION);

    // then it has the given incarnation, and checks a configuration like a server without one
    final var response =
        configure(
            ConfigureRequest.builder()
                .withTerm(4)
                .withLeader(id2)
                .withIndex(12)
                .withConfigurationTerm(4)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(
                    List.of(
                        member(id1, Type.ACTIVE, 5),
                        member(id2, Type.ACTIVE, 0),
                        member(sender, Type.ACTIVE, 0)))
                .build());
    org.assertj.core.api.SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(server.getContext().getLocalIncarnation())
              .describedAs("incarnation")
              .isEqualTo(INCARNATION);
          softly.assertThat(response.status()).describedAs("configure").isEqualTo(Status.ERROR);
        });
  }

  /** Starts a server on the directory of member 1, which has the given incarnation. */
  private RaftServer startWithoutConfiguration(final long incarnation) {
    storeIncarnation(incarnation);
    final var server = createServer(id1);
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    return server;
  }

  /**
   * Gives the directory of member 1 the incarnation that a server without data would generate, so
   * that a test knows it. A directory that has one keeps it.
   */
  private void storeIncarnation(final long incarnation) {
    try (final var meta = storage(id1).openMetaStore()) {
      if (meta.loadIncarnation().isEmpty()) {
        meta.storeIncarnation(incarnation);
      }
    }
  }

  private RaftServer createServer(final MemberId id) {
    return createServer(id, protocolFactory.newServerProtocol(id));
  }

  private RaftStorage storage(final MemberId id) {
    return RaftStorage.builder(meterRegistry)
        .withDirectory(tmp.resolve(id.id()).toFile())
        .withSnapshotStore(new TestSnapshotStore(new AtomicReference<>()))
        .withMaxSegmentSize(1024 * 10)
        .build();
  }

  private RaftServer createServer(final MemberId id, final RaftServerProtocol protocol) {
    final var storage = storage(id);
    final var partitionConfig =
        new RaftPartitionConfig()
            .setElectionTimeout(Duration.ofMillis(500))
            .setHeartbeatInterval(Duration.ofMillis(100));
    final var server =
        RaftServer.builder(id)
            .withMembershipService(
                StaticClusterMembershipService.of(id, id.equals(id1) ? id2 : id1, sender))
            .withProtocol(protocol)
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
}
