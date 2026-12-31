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
import io.atomix.raft.RaftException.NoLeader;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A partition that never changed its members has configuration index 0, which hides from a probe
 * that it exists. The first leader of the system partition therefore appends a configuration entry
 * with the members it started with, before it announces its leadership and before any other entry.
 * A data partition keeps configuration index 0.
 */
final class RaftFirstConfigurationEntryTest {
  private final MemberId id1 = MemberId.from("1");
  private final MemberId id2 = MemberId.from("2");
  private final MemberId id3 = MemberId.from("3");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  private final Map<RaftServer, Long> announcedTerms = new ConcurrentHashMap<>();
  private final Map<MemberId, TestRaftServerProtocol> protocols = new ConcurrentHashMap<>();
  private int maxAppendBatchSize = new RaftPartitionConfig().getMaxAppendBatchSize();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @AfterEach
  void cleanup() {
    for (final var server : servers) {
      server.shutdown().join();
    }
  }

  @Test
  void shouldHaveAConfigurationIndexAboveZeroWhenTheLeaderIsAnnounced() {
    // given servers that record the configuration index when they announce their leadership
    final var announced = new CopyOnWriteArrayList<Long>();
    final var started = startCluster(true, announced);

    // when the first leader is elected
    final var leader = awaitLeader(started);

    // then the configuration entry came right after the initial entry, and before the leader
    // announced itself
    assertThat(announced).isNotEmpty().allSatisfy(index -> assertThat(index).isEqualTo(2L));
    assertThat(configurationIndex(leader)).isEqualTo(2L);
    assertThat(entryTypes(leader)).containsExactly("initial", "configuration");
  }

  @Test
  void shouldAppendTheConfigurationEntryBeforeAnyOtherEntry() {
    // given a leader that was elected
    final var leader = awaitLeader(startCluster(true, new CopyOnWriteArrayList<>()));

    // when an entry is appended as soon as the leadership is announced
    final var index = appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();

    // then it is behind the initial entry and the configuration entry
    assertThat(index).isEqualTo(3L);
    assertThat(entryTypes(leader)).containsExactly("initial", "configuration", "application");
  }

  @Test
  void shouldRejectAnEarlyWriteUntilTheFirstConfigurationCommits() {
    // given the leader is installed but its no-op has not reached a majority
    final var noOp = new CompletableFuture<Void>();
    final var configuration = new CompletableFuture<Void>();
    for (final var id : List.of(id1, id2, id3)) {
      protocols
          .computeIfAbsent(id, protocolFactory::newServerProtocol)
          .interceptDelivery(
              VersionedAppendRequest.class,
              (receiver, request) ->
                  request.entries().stream().anyMatch(entry -> entry.index() >= 2)
                      ? configuration
                      : noOp);
    }
    final var announced = new CopyOnWriteArrayList<Long>();
    final var cluster = createCluster(true, announced);
    cluster.forEach(server -> server.bootstrap(id1, id2, id3));
    final var leader = awaitLeaderOnly(cluster);
    try {
      // when an appender is obtained before the no-op and then before the configuration commits
      assertThat(appendEntry(leader))
          .failsWithin(Duration.ofSeconds(2))
          .withThrowableThat()
          .withRootCauseInstanceOf(NoLeader.class);
      assertThat(entryTypes(leader)).containsExactly("initial");
      noOp.complete(null);
      Awaitility.await().until(() -> configurationIndex(leader) == 2);
      assertThat(appendEntry(leader))
          .failsWithin(Duration.ofSeconds(2))
          .withThrowableThat()
          .withRootCauseInstanceOf(NoLeader.class);
      assertThat(announced).isEmpty();
    } finally {
      noOp.complete(null);
      configuration.complete(null);
    }

    // then the first successful application write follows the committed configuration
    assertThat(awaitLeader(cluster)).isSameAs(leader);
    assertThat(appendEntry(leader)).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(3L);
    assertThat(entryTypes(leader)).containsExactly("initial", "configuration", "application");
  }

  @Test
  void shouldCarryTheMembersOfTheConfigurationInTheEntry() {
    // given
    final var leader = awaitLeader(startCluster(true, new CopyOnWriteArrayList<>()));

    // then the entry has the three members, and the configuration still has them
    assertThat(configurationEntryMembers(leader)).containsExactlyInAnyOrder("1", "2", "3");
    assertThat(
            onRaftThread(
                leader,
                () ->
                    leader.getContext().getCluster().getConfiguration().newMembers().stream()
                        .map(member -> member.memberId().id())
                        .toList()))
        .containsExactlyInAnyOrder("1", "2", "3");
  }

  @Test
  void shouldEndWithOneConfigurationEntryWhenTheLeaderChangesRightAfterTheElection() {
    // given the first leader, which is stopped as soon as it is elected, so that its entry may or
    // may not have reached the others
    final var started = startCluster(true, new CopyOnWriteArrayList<>());
    final var first = awaitLeaderOnly(started);
    final var remaining = new ArrayList<>(started);
    remaining.remove(first);
    stop(first);

    // when another leader is elected
    final var second = awaitLeader(remaining);

    // then its configuration index is above 0, and each log has exactly one configuration entry
    assertThat(configurationIndex(second)).isEqualTo(2L);
    Awaitility.await("every remaining server has the configuration entry")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(
            () ->
                remaining.forEach(
                    server ->
                        assertThat(entryTypes(server))
                            .filteredOn("configuration"::equals)
                            .hasSize(1)));
  }

  @Test
  void shouldAppendTheConfigurationEntryWhenTheFollowersHaveTheConfigurationButNotItsEntry() {
    // given a first leader whose followers take its configuration, but whose configuration entry
    // at index 2 does not reach them; one entry per request, so that the initial entry still does
    final var blocked = new AtomicBoolean(true);
    final Function<VersionedAppendRequest, CompletableFuture<Void>> dropConfigurationEntry =
        request ->
            blocked.get() && request.entries().stream().anyMatch(entry -> entry.index() >= 2)
                ? new CompletableFuture<>()
                : CompletableFuture.completedFuture(null);
    maxAppendBatchSize = 1;
    for (final var id : List.of(id1, id2, id3)) {
      protocols
          .computeIfAbsent(id, protocolFactory::newServerProtocol)
          .interceptRequest(VersionedAppendRequest.class, dropConfigurationEntry);
    }
    final var started = startCluster(true, new CopyOnWriteArrayList<>());
    final var first = awaitLeaderOnly(started);
    final var remaining = new ArrayList<>(started);
    remaining.remove(first);
    Awaitility.await("the followers have the configuration of the entry")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(
            () ->
                remaining.forEach(server -> assertThat(configurationIndex(server)).isEqualTo(2L)));
    assertThat(remaining).allSatisfy(server -> assertThat(entryTypes(server)).hasSize(1));

    // when the first leader stops, and another one is elected
    stop(first);
    blocked.set(false);
    final var second = awaitLeader(remaining);
    appendEntry(second).orTimeout(10, TimeUnit.SECONDS).join();

    // then the new leader appended the configuration entry that its log did not have
    Awaitility.await("every remaining server has the configuration entry")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(
            () ->
                remaining.forEach(
                    server ->
                        assertThat(entryTypes(server))
                            .filteredOn("configuration"::equals)
                            .hasSize(1)));
  }

  @Test
  void shouldKeepConfigurationIndexZeroInADataPartition() {
    // given servers that are not the system partition
    final var announced = new CopyOnWriteArrayList<Long>();
    final var leader = awaitLeader(startCluster(false, announced));

    // when an entry commits
    appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();

    // then the configuration index is still 0, and the log has no configuration entry
    assertThat(announced).isNotEmpty().allSatisfy(index -> assertThat(index).isZero());
    assertThat(configurationIndex(leader)).isZero();
    assertThat(entryTypes(leader)).containsExactly("initial", "application");
  }

  @Test
  void shouldNotAppendAnotherConfigurationEntryAfterARestart() {
    // given a leader with its configuration entry, and all servers restarted with their data
    final var started = startCluster(true, new CopyOnWriteArrayList<>());
    final var indexBefore = configurationIndex(awaitLeader(started));
    final var directories = List.of(id1, id2, id3);
    started.forEach(this::stop);
    final var restarted = new ArrayList<RaftServer>();
    for (final var id : directories) {
      final var others = directories.stream().filter(other -> !other.equals(id)).toList();
      restarted.add(createServer(id, true, new CopyOnWriteArrayList<>(), others));
    }
    CompletableFuture.allOf(
            restarted.stream()
                .map(server -> server.bootstrap(id1, id2, id3))
                .toArray(CompletableFuture[]::new))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();

    // when a new leader is elected
    final var leader = awaitLeader(restarted);

    // then the configuration index is the one from before, and there is still one entry
    assertThat(configurationIndex(leader)).isEqualTo(indexBefore);
    assertThat(entryTypes(leader)).filteredOn("configuration"::equals).hasSize(1);
  }

  @Test
  void shouldNotAppendAnotherConfigurationEntryWhenALegacyRequestStoredTheDisseminationTerm() {
    // given a follower B that learns the configuration from a request without configurationTerm,
    // sent under a later term than the term of the configuration entry, before it has the entry
    final var blocked = new AtomicBoolean(true);
    final var votesBlocked = new AtomicBoolean(false);
    maxAppendBatchSize = 1;
    for (final var id : List.of(id1, id2, id3)) {
      final var protocol = protocols.computeIfAbsent(id, protocolFactory::newServerProtocol);
      protocol.interceptDelivery(
          VersionedAppendRequest.class,
          (receiver, request) ->
              blocked.get()
                      && receiver.equals(id3)
                      && request.entries().stream().anyMatch(entry -> entry.index() >= 2)
                  ? new CompletableFuture<>()
                  : CompletableFuture.completedFuture(null));
      protocol.interceptDelivery(
          ConfigureRequest.class,
          (receiver, request) ->
              blocked.get() && receiver.equals(id3)
                  ? new CompletableFuture<>()
                  : CompletableFuture.completedFuture(null));
      protocol.interceptDelivery(
          VoteRequest.class,
          (receiver, request) ->
              (votesBlocked.get() ? receiver.equals(id3) : request.candidate().equals(id3))
                  ? CompletableFuture.failedFuture(new IllegalStateException("blocked"))
                  : CompletableFuture.completedFuture(null));
      // without votes the other survivor cannot win, but a poll that B accepts still lets it start
      // elections, whose terms can stay ahead of B's
      protocol.interceptDelivery(
          PollRequest.class,
          (receiver, request) ->
              votesBlocked.get() && receiver.equals(id3)
                  ? CompletableFuture.failedFuture(new IllegalStateException("blocked"))
                  : CompletableFuture.completedFuture(null));
    }
    final var started = startCluster(true, new CopyOnWriteArrayList<>());
    final var first = awaitLeaderOnly(started);
    final var target = started.get(2);
    final var entryTerm = first.getTerm();
    final var firstConfiguration =
        onRaftThread(first, () -> first.getContext().getCluster().getConfiguration());
    assertThat(firstConfiguration.index()).isEqualTo(2L);
    final var legacyRequest =
        ConfigureRequest.builder()
            .withTerm(entryTerm + 3)
            .withLeader(first.getContext().getCluster().getLocalMember().memberId())
            .withIndex(firstConfiguration.index())
            .withTime(firstConfiguration.time())
            .withNewMembers(firstConfiguration.newMembers())
            .withOldMembers(firstConfiguration.oldMembers())
            .withFenced(firstConfiguration.fenced())
            .withMembershipVersion(firstConfiguration.membershipVersion())
            .build();
    onRaftThread(target, () -> target.getContext().getRaftRole().onConfigure(legacyRequest));
    assertThat(onRaftThread(target, () -> target.getContext().getCluster().getConfiguration()))
        .satisfies(
            configuration -> {
              assertThat(configuration.index()).isEqualTo(2L);
              assertThat(configuration.term()).isEqualTo(entryTerm + 3);
            });

    // and B gets the entry (term entryTerm) from a later leader, which is then stopped
    blocked.set(false);
    final var second =
        Awaitility.await("a leader of a later term than the legacy request")
            .atMost(Duration.ofSeconds(20))
            .until(
                () ->
                    started.stream()
                        .filter(server -> server.isLeader() && server.getTerm() > entryTerm + 3)
                        .findFirst()
                        .orElse(null),
                java.util.Objects::nonNull);
    // the whole log, or the other survivor would reject B for having a shorter one
    Awaitility.await("B has the log of that leader, with the configuration entry")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(
            () ->
                assertThat(entryTypes(target))
                    .contains("configuration")
                    .isEqualTo(entryTypes(second)));
    votesBlocked.set(true); // the other survivor cannot win, so that B has to
    stop(second);

    // when B becomes the leader
    final var leader = awaitLeader(List.of(target));
    appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();

    // then it found the entry in its log, and did not append another one
    assertThat(entryTypes(leader)).filteredOn("configuration"::equals).hasSize(1);
  }

  private List<RaftServer> startCluster(
      final boolean systemPartition, final List<Long> announcedAtIndex) {
    final var cluster = createCluster(systemPartition, announcedAtIndex);
    CompletableFuture.allOf(
            cluster.stream()
                .map(server -> server.bootstrap(id1, id2, id3))
                .toArray(CompletableFuture[]::new))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    return cluster;
  }

  private List<RaftServer> createCluster(
      final boolean systemPartition, final List<Long> announcedAtIndex) {
    final var s1 = createServer(id1, systemPartition, announcedAtIndex, List.of(id2, id3));
    final var s2 = createServer(id2, systemPartition, announcedAtIndex, List.of(id1, id3));
    final var s3 = createServer(id3, systemPartition, announcedAtIndex, List.of(id1, id2));
    return List.of(s1, s2, s3);
  }

  private RaftServer awaitLeader(final List<RaftServer> candidates) {
    return Awaitility.await("leadership was announced for the current term")
        .atMost(Duration.ofSeconds(20))
        .until(
            () ->
                candidates.stream()
                    .filter(RaftServer::isLeader)
                    .filter(
                        server -> Long.valueOf(server.getTerm()).equals(announcedTerms.get(server)))
                    .findFirst()
                    .orElse(null),
            java.util.Objects::nonNull);
  }

  private RaftServer awaitLeaderOnly(final List<RaftServer> candidates) {
    final var leader = new AtomicReference<RaftServer>();
    Awaitility.await("a leader is elected")
        .atMost(Duration.ofSeconds(30))
        .until(
            () -> {
              candidates.stream()
                  .filter(server -> server.getRole() == Role.LEADER)
                  .findAny()
                  .ifPresent(leader::set);
              return leader.get() != null;
            });
    return leader.get();
  }

  private RaftServer createServer(
      final MemberId id,
      final boolean systemPartition,
      final List<Long> announcedAtIndex,
      final List<MemberId> others) {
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
    partitionConfig.setMaxAppendBatchSize(maxAppendBatchSize);
    partitionConfig.setSystemPartition(systemPartition);
    final var server =
        RaftServer.builder(id)
            .withMembershipService(
                StaticClusterMembershipService.of(id, others.toArray(MemberId[]::new)))
            .withProtocol(protocols.computeIfAbsent(id, protocolFactory::newServerProtocol))
            .withStorage(storage)
            .withPartitionConfig(partitionConfig)
            .withMeterRegistry(meterRegistry)
            .build();
    server.addRoleChangeListener(
        (role, term) -> {
          if (role == Role.LEADER) {
            announcedAtIndex.add(configurationIndexUnsafe(server));
            announcedTerms.put(server, term);
          }
        });
    servers.add(server);
    return server;
  }

  private void stop(final RaftServer server) {
    server.shutdown().join();
    servers.remove(server);
  }

  /** The listener is called on the Raft thread, where the configuration can be read directly. */
  private static long configurationIndexUnsafe(final RaftServer server) {
    return server.getContext().getCluster().getConfiguration().index();
  }

  private static long configurationIndex(final RaftServer server) {
    return onRaftThread(server, () -> configurationIndexUnsafe(server));
  }

  private static CompletableFuture<Long> appendEntry(final RaftServer leader) {
    final var result = new AppendResult();
    onRaftThread(
        leader,
        () -> {
          ((LeaderRole) leader.getContext().getRaftRole())
              .appendEntry(-1, -1, ByteBuffer.wrap(new byte[0]), result);
          return null;
        });
    return result.commit();
  }

  private static List<String> entryTypes(final RaftServer server) {
    return onRaftThread(
        server,
        () -> {
          final var types = new ArrayList<String>();
          try (final var reader = server.getContext().getLog().openUncommittedReader()) {
            while (reader.hasNext()) {
              final var entry = reader.next();
              types.add(
                  entry.entry() instanceof ConfigurationEntry
                      ? "configuration"
                      : entry.isApplicationEntry() ? "application" : "initial");
            }
          }
          return types;
        });
  }

  private static List<String> configurationEntryMembers(final RaftServer server) {
    return onRaftThread(
        server,
        () -> {
          try (final var reader = server.getContext().getLog().openUncommittedReader()) {
            while (reader.hasNext()) {
              final var entry = reader.next();
              if (entry.entry() instanceof ConfigurationEntry) {
                final var configuration = (ConfigurationEntry) entry.entry();
                return configuration.newMembers().stream()
                    .map(member -> member.memberId().id())
                    .toList();
              }
            }
          }
          return List.<String>of();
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
}
