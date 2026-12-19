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
import io.atomix.raft.cluster.RaftConfigurationView;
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
import io.atomix.raft.storage.system.Configuration;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A server that starts without a configuration could be a voter in the configuration of the
 * cluster, with an empty log and no record of its last vote. So it takes part only after the leader
 * has made it a passive member of its own incarnation.
 */
final class RaftStartWithoutConfigurationTest {
  private static final long INCARNATION = 7;
  private static final MemberId ID_1 = MemberId.from("1");
  private static final MemberId ID_2 = MemberId.from("2");
  private static final MemberId SENDER = MemberId.from("3");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  private boolean systemPartition;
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
    final var server = createServer(ID_1);

    // when
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();

    // then it has an incarnation that no initial member has, and that it stored
    final var incarnation = server.getContext().getLocalIncarnation();
    assertThat(incarnation).isNotZero();
    assertThat(onRaftThread(server, () -> server.getContext().getMetaStore().loadIncarnation()))
        .hasValue(incarnation);

    // and it is the same incarnation after a restart
    stop(server);
    final var restarted = createServer(ID_1);
    restarted.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    assertThat(restarted.getContext().getLocalIncarnation()).isEqualTo(incarnation);
  }

  @Test
  void shouldNotVotePollOrStartAnElection() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);
    final var protocol = protocolFactory.newServerProtocol(SENDER);

    // when
    final var vote =
        protocol
            .vote(
                ID_1,
                VoteRequest.builder()
                    .withTerm(5)
                    .withCandidate(SENDER)
                    .withLastLogIndex(10)
                    .withLastLogTerm(5)
                    .build())
            .join();
    final var poll =
        protocol
            .poll(
                ID_1,
                PollRequest.builder()
                    .withTerm(5)
                    .withCandidate(SENDER)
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

  @ParameterizedTest(name = "{0}")
  @MethodSource("rejectedConfigurations")
  void shouldRejectAConfiguration(
      final String reason, final List<RaftMember> newMembers, final List<RaftMember> oldMembers) {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when
    final var response = configure(configuration(newMembers, oldMembers));

    // then
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.incarnation()).isEqualTo(INCARNATION);
    assertStillWithoutConfiguration(server);
  }

  private static Stream<Arguments> rejectedConfigurations() {
    final var other = member(ID_2, Type.ACTIVE, 0);
    final var passive = member(ID_1, Type.PASSIVE, INCARNATION);
    return Stream.of(
        Arguments.of("it is a voter", List.of(member(ID_1, Type.ACTIVE, INCARNATION), other), null),
        Arguments.of(
            "it has a different incarnation",
            List.of(member(ID_1, Type.PASSIVE, INCARNATION + 1), other),
            null),
        Arguments.of("it is not a member", List.of(other), null),
        Arguments.of(
            "the old members have it with a different incarnation",
            List.of(passive, other),
            List.of(member(ID_1, Type.PASSIVE, INCARNATION - 1), other)),
        // it would vote, without a log, until the joint configuration is left
        Arguments.of(
            "the old members have it as a voter",
            List.of(passive, other),
            List.of(member(ID_1, Type.ACTIVE, INCARNATION), other)));
  }

  @Test
  void shouldAcceptAConfigurationWithItAsPassiveOfItsOwnIncarnationAndStoreItOnlyOnceCommitted() {
    // given
    final var server = startWithoutConfiguration(INCARNATION);

    // when the configuration is not committed: the commit index of the server is behind its index
    final var response =
        configure(
            configuration(
                List.of(member(ID_1, Type.PASSIVE, INCARNATION), member(ID_2, Type.ACTIVE, 0))));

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
  void shouldTellItsListenersWhenItDropsTheConfigurationThatAdmittedIt() {
    // given a server of the system partition that took a configuration at index 4, which a
    // listener was told of
    systemPartition = true;
    final var server = startWithoutConfiguration(INCARNATION);
    final var told = new CopyOnWriteArrayList<Optional<RaftConfigurationView>>();
    server.addConfigurationListener(view -> told.add(Optional.ofNullable(view)));
    final var members =
        List.of(member(ID_1, Type.PASSIVE, INCARNATION), member(ID_2, Type.ACTIVE, 0));
    assertThat(configure(configuration(members)).status()).isEqualTo(Status.OK);
    assertThat(told).last().matches(view -> view.orElseThrow().index() == 4);

    // when another entry than that configuration commits at its index
    onRaftThread(
        server,
        () -> {
          final var context = server.getContext();
          for (int index = 1; index <= 4; index++) {
            context.getLog().append(new RaftLogEntry(3, new InitialEntry()));
          }
          return context.setCommitIndex(4);
        });

    // then it has no configuration, and the listener knows
    assertThat(server.configuration().join()).isNull();
    assertThat(server.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(told).last().isEqualTo(Optional.empty());
  }

  @Test
  void shouldResumeReplicationAfterRestartBeforeTheFirstLocalCommit() {
    // given the leader delivered the configuration but no log entries to the passive replica
    final var protocol = protocolFactory.newServerProtocol(ID_2);
    protocol.interceptDelivery(
        VersionedAppendRequest.class, (id, request) -> new CompletableFuture<>());
    final var leader = createServer(ID_2, protocol);
    leader.bootstrap(ID_2).orTimeout(10, TimeUnit.SECONDS).join();
    final var replica = startWithoutConfiguration(INCARNATION);
    final var cluster = leader.getContext().getCluster();
    final var response =
        protocolFactory
            .newServerProtocol(SENDER)
            .reconfigure(
                ID_2,
                ReconfigureRequest.builder()
                    .withIndex(onRaftThread(leader, () -> cluster.getConfiguration().index()))
                    .withTerm(onRaftThread(leader, cluster::getConfigurationTerm))
                    .withMembers(
                        List.of(
                            member(ID_2, Type.ACTIVE, 0), member(ID_1, Type.PASSIVE, INCARNATION)))
                    .from(ID_2.id())
                    .build())
            .orTimeout(10, TimeUnit.SECONDS)
            .join();
    assertThat(response.status()).isEqualTo(Status.OK);
    Awaitility.await()
        .until(
            () ->
                onRaftThread(leader, () -> cluster.getMemberContext(ID_1).getConfigIndex())
                    == response.index());
    assertThat(replica.getRole()).isEqualTo(Role.PASSIVE);
    final var term = leader.getTerm();

    // when the replica loses the provisional configuration, but keeps its incarnation
    stop(replica);
    final var restarted = createServer(ID_1);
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
        new TestRaftServerProtocol(ID_1, new ConcurrentHashMap<>()) {
          @Override
          public void registerConfigureHandler(
              final Function<ConfigureRequest, CompletableFuture<ConfigureResponse>> handler) {
            super.registerConfigureHandler(handler);
            response.set(
                handler.apply(
                    configuration(
                        List.of(
                            member(ID_1, Type.ACTIVE, INCARNATION),
                            member(ID_2, Type.ACTIVE, 0)))));
          }
        };
    storeIncarnation(INCARNATION);
    final var server = createServer(ID_1, protocol);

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
    final var protocol = protocolFactory.newServerProtocol(ID_1);
    final var first = createServer(ID_1, protocol);
    final var second = createServer(ID_1, protocol);
    first.bootstrap(ID_1).orTimeout(30, TimeUnit.SECONDS).join();
    second.bootstrap(ID_1).orTimeout(30, TimeUnit.SECONDS).join();
    final var directory = tmp.resolve(ID_1.id()).toFile();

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
    final var server = createServer(ID_1, protocolFactory.newServerProtocol(ID_1));
    final var start = server.join(Type.INACTIVE, List.of(ID_2));
    assertThat(start).failsWithin(Duration.ofSeconds(30));
    final var directory = tmp.resolve(ID_1.id()).toFile();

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
            List.of(member(ID_1, Type.PASSIVE, INCARNATION), member(ID_2, Type.ACTIVE, 0))));
    Awaitility.await().until(() -> server.getRole() == Role.PASSIVE);

    // when a later configuration promotes it, without the check of a server that has none
    final var response =
        configure(
            ConfigureRequest.builder()
                .withTerm(3)
                .withLeader(ID_2)
                .withIndex(9)
                .withConfigurationTerm(3)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(
                    List.of(member(ID_1, Type.ACTIVE, INCARNATION), member(ID_2, Type.ACTIVE, 0)))
                .build());

    // then the check of the start does not apply any more
    assertThat(response.status()).isEqualTo(Status.OK);
  }

  @Test
  void shouldFailASecondStartOnTheSameDirectoryWhileTheFirstServerIsOpen() {
    // given a server, and a broker whose other servers of the member share its protocol
    final var protocol = protocolFactory.newServerProtocol(ID_1);
    storeIncarnation(INCARNATION);
    final var first = createServer(ID_1, protocol);
    first.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();

    // when a second server starts on the same directory, without a configuration or by joining
    final var withoutConfiguration = createServer(ID_1, protocol);
    final var joining = createServer(ID_1, protocol);

    // then both fail, and the first keeps running and answering
    assertThatThrownBy(() -> withoutConfiguration.startWithoutConfiguration().join())
        .hasRootCauseInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> joining.join(Type.PASSIVE, List.of(ID_2)).orTimeout(5, TimeUnit.SECONDS).join())
        .hasRootCauseInstanceOf(IllegalStateException.class);
    assertThat(first.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(
            configure(
                    configuration(
                        List.of(
                            member(ID_1, Type.PASSIVE, INCARNATION), member(ID_2, Type.ACTIVE, 0))))
                .status())
        .isEqualTo(Status.OK);
    Awaitility.await("the first server took the configuration")
        .atMost(Duration.ofSeconds(10))
        .until(() -> first.getRole() == Role.PASSIVE);

    // and a start succeeds once the first server is shut down
    stop(first);
    assertThat(createServer(ID_1).startWithoutConfiguration().join()).isNotNull();
  }

  @Test
  void shouldNotOverwriteTheMetadataOfTheRunningServerWhenAStartIsRejected() {
    // given a running server, and a second server of its directory that read the metadata before
    // the running one stored a newer term
    final var protocol = protocolFactory.newServerProtocol(ID_1);
    storeIncarnation(INCARNATION);
    final var first = createServer(ID_1, protocol);
    first.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    final var second = createServer(ID_1, protocol);
    configure(
        configuration(
            List.of(member(ID_1, Type.PASSIVE, INCARNATION), member(ID_2, Type.ACTIVE, 0))));
    assertThat(onRaftThread(first, () -> first.getContext().getMetaStore().loadTerm()))
        .isEqualTo(3);

    // when the start of the second server is rejected
    assertThatThrownBy(() -> second.startWithoutConfiguration().join())
        .hasRootCauseInstanceOf(IllegalStateException.class);

    // then the stored term is still the one of the running server
    try (final var meta = storage(ID_1).openMetaStore()) {
      assertThat(meta.loadTerm()).isEqualTo(3);
    }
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
                member(ID_1, Type.PASSIVE, INCARNATION),
                member(ID_2, Type.ACTIVE, 0),
                member(SENDER, Type.ACTIVE, 0))));
    Awaitility.await().until(() -> server.getRole() == Role.PASSIVE);
    stop(server);
    // and the leader had replicated the entries before that configuration, among them an older
    // configuration in which an earlier life (incarnation 5) of the member is a voter
    try (final var meta = storage(ID_1).openMetaStore();
        final var log = storage(ID_1).openLog(meta, null)) {
      log.append(new RaftLogEntry(1, new InitialEntry()));
      log.append(
          new RaftLogEntry(
              1,
              new ConfigurationEntry(
                  Instant.now().toEpochMilli(),
                  List.of(
                      member(ID_1, Type.ACTIVE, 5),
                      member(ID_2, Type.ACTIVE, 0),
                      member(SENDER, Type.ACTIVE, 0)))));
      log.flush();
    }

    // when it restarts, again without a stored configuration
    final var restarted = startWithoutConfiguration(INCARNATION);

    // then it must not be a voter, as it has no record of the votes of its earlier life
    final var vote =
        protocolFactory
            .newServerProtocol(SENDER)
            .vote(
                ID_1,
                VoteRequest.builder()
                    .withTerm(3)
                    .withCandidate(SENDER)
                    .withLastLogIndex(10)
                    .withLastLogTerm(3)
                    .build())
            .orTimeout(10, TimeUnit.SECONDS)
            .join();
    assertThat(restarted.getContext().getLocalIncarnation()).isEqualTo(INCARNATION);
    assertThat(restarted.getRole()).isNotEqualTo(Role.FOLLOWER);
    assertThat(vote.voted()).isFalse();
  }

  @Test
  void shouldKeepItsIncarnationWhenTheStoredConfigurationDoesNotHaveIt() {
    // given a directory whose stored configuration no longer has the member, as it was removed
    try (final var meta = storage(ID_1).openMetaStore()) {
      meta.storeConfiguration(
          new Configuration(
              9,
              3,
              Instant.now().toEpochMilli(),
              List.of(member(ID_2, Type.ACTIVE, 0), member(SENDER, Type.ACTIVE, 0))));
    }

    // when it starts without a configuration
    final var server = startWithoutConfiguration(INCARNATION);

    // then it has the given incarnation, and checks a configuration like a server without one
    final var response =
        configure(
            ConfigureRequest.builder()
                .withTerm(4)
                .withLeader(ID_2)
                .withIndex(12)
                .withConfigurationTerm(4)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(
                    List.of(
                        member(ID_1, Type.ACTIVE, 5),
                        member(ID_2, Type.ACTIVE, 0),
                        member(SENDER, Type.ACTIVE, 0)))
                .build());
    assertThat(server.getContext().getLocalIncarnation()).isEqualTo(INCARNATION);
    assertThat(response.status()).isEqualTo(Status.ERROR);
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
        .newServerProtocol(SENDER)
        .configure(ID_1, request)
        .orTimeout(10, TimeUnit.SECONDS)
        .join();
  }

  private ConfigureRequest configuration(final List<RaftMember> members) {
    return configuration(members, null);
  }

  private ConfigureRequest configuration(
      final List<RaftMember> newMembers, final List<RaftMember> oldMembers) {
    final var request =
        ConfigureRequest.builder()
            .withTerm(3)
            .withLeader(ID_2)
            .withIndex(4)
            .withConfigurationTerm(3)
            .withTime(Instant.now().toEpochMilli())
            .withNewMembers(newMembers);
    if (oldMembers != null) {
      request.withOldMembers(oldMembers);
    }
    return request.build();
  }

  private static RaftMember member(final MemberId id, final Type type, final long incarnation) {
    return new DefaultRaftMember(id, type, Instant.now(), incarnation);
  }

  /** Starts a server on the directory of member 1, which has the given incarnation. */
  private RaftServer startWithoutConfiguration(final long incarnation) {
    storeIncarnation(incarnation);
    final var server = createServer(ID_1);
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    return server;
  }

  /**
   * Gives the directory of member 1 the incarnation that a server without data would generate, so
   * that a test knows it. A directory that has one keeps it.
   */
  private void storeIncarnation(final long incarnation) {
    try (final var meta = storage(ID_1).openMetaStore()) {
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
    partitionConfig.setSystemPartition(systemPartition);
    final var server =
        RaftServer.builder(id)
            .withMembershipService(
                StaticClusterMembershipService.of(id, id.equals(ID_1) ? ID_2 : ID_1, SENDER))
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
