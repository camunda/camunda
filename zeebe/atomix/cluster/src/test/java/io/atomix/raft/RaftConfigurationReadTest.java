/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.MemberReplicationState;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The read and the listener of the configuration, and the replication state that the leader keeps
 * for each member. The membership component of the system partition decides from them.
 */
final class RaftConfigurationReadTest {
  private static final MemberId ID1 = MemberId.from("1");
  private static final MemberId ID2 = MemberId.from("2");
  private static final MemberId ID3 = MemberId.from("3");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  private final Map<MemberId, List<RaftConfigurationView>> told = new HashMap<>();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @AfterEach
  void cleanup() {
    for (final var server : servers) {
      server.shutdown().join();
    }
  }

  @Test
  void shouldTellTheInitialConfigurationFirstAndReadTheCurrentOne() {
    // when three voters start with their initial configuration
    final var cluster = startCluster(true, ID1, ID2, ID3);
    awaitLeader(cluster);

    // then the listener of each was told of it first, and the read gives the last one it was told
    // of; the entry that the first leader of the system partition appends comes after it
    for (final var server : cluster) {
      final var first = told.get(idOf(server)).getFirst();
      assertThat(first.index()).isZero();
      assertThat(first.committed()).isTrue();
      assertThat(first.forced()).isFalse();
      assertThat(first.joint()).isFalse();
      assertThat(first.members())
          .extracting(RaftMember::memberId, RaftMember::getType, RaftMember::incarnation)
          .containsExactlyInAnyOrder(
              tuple(ID1, Type.ACTIVE, 0L),
              tuple(ID2, Type.ACTIVE, 0L),
              tuple(ID3, Type.ACTIVE, 0L));
      assertThat(first.oldMembers()).isEmpty();
      assertThat(first.fenced()).isEmpty();
      assertThat(first.membershipVersion()).isZero();
      Awaitility.await("the entry of the first leader is committed on " + idOf(server))
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> {
                assertThat(told.get(idOf(server)).getLast().committed()).isTrue();
                assertThat(told.get(idOf(server)).getLast().index()).isPositive();
                assertThat(server.configuration().join())
                    .isEqualTo(told.get(idOf(server)).getLast());
              });
    }
  }

  @Test
  void shouldTellAndReadAJointConfigurationThatIsNotCommittedYetAndThenTheCommittedOne() {
    // given three voters, of which the leader cannot reach the others
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    followers.forEach(follower -> protocolFactory.partition(idOf(follower)));

    // when a change removes a voter
    final var staying = idOf(followers.getFirst());
    final var leaving = idOf(followers.getLast());
    final var members =
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(staying, Type.ACTIVE, 0L));
    final var response = sendReconfigure(leader, members, List.of(), 4L);

    // then the read and the listener give the joint configuration, which is not committed
    Awaitility.await("the joint configuration was appended")
        .atMost(Duration.ofSeconds(10))
        .until(() -> leader.configuration().join().joint());
    final var joint = leader.configuration().join();
    assertThat(joint.committed()).isFalse();
    assertThat(joint.forced()).isFalse();
    assertThat(joint.membershipVersion()).isEqualTo(4L);
    assertThat(joint.members())
        .extracting(RaftMember::memberId)
        .containsExactlyInAnyOrder(idOf(leader), staying);
    assertThat(joint.oldMembers())
        .extracting(RaftMember::memberId)
        .containsExactlyInAnyOrder(ID1, ID2, ID3);
    assertThat(told.get(idOf(leader)).getLast()).isEqualTo(joint);

    // and when the others answer again, the configuration that ends the joint phase commits
    followers.forEach(follower -> protocolFactory.heal(idOf(follower)));
    assertThat(response.orTimeout(30, TimeUnit.SECONDS).join().status()).isEqualTo(Status.OK);
    final var committed = leader.configuration().join();
    assertThat(committed.committed()).isTrue();
    assertThat(committed.joint()).isFalse();
    assertThat(committed.members())
        .extracting(RaftMember::memberId)
        .containsExactlyInAnyOrder(idOf(leader), staying);
    assertThat(committed.fenced()).containsExactly(new FencedMember(leaving, 0L));
    assertThat(committed.membershipVersion()).isEqualTo(4L);

    // and the listener was told of each state of each configuration once, the appended one first
    final var states =
        told.get(idOf(leader)).stream().map(view -> tuple(view.index(), view.committed())).toList();
    assertThat(states).doesNotHaveDuplicates();
    assertThat(told.get(idOf(leader)).getLast()).isEqualTo(committed);
    told.get(idOf(leader))
        .forEach(
            view -> {
              if (view.committed() && view.index() > 0) {
                assertThat(states).contains(tuple(view.index(), false));
                assertThat(states.indexOf(tuple(view.index(), false)))
                    .isLessThan(states.indexOf(tuple(view.index(), true)));
              }
            });
  }

  @Test
  void shouldTellAndReadAForcedConfiguration() {
    // given three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var caller = followersOf(cluster, leader).getFirst();

    // when a voter forces its own configuration with a fence entry and a version
    final var fence = new FencedMember(idOf(leader), 0L);
    final var members =
        List.of(
            member(idOf(caller), Type.ACTIVE, 0L),
            member(idOf(followersOf(cluster, leader).getLast()), Type.ACTIVE, 0L));
    caller.forceConfigure(members, List.of(fence), 7L).orTimeout(30, TimeUnit.SECONDS).join();

    // then the read and the listener give a forced, committed configuration
    final var view = caller.configuration().join();
    assertThat(view.forced()).isTrue();
    assertThat(view.committed()).isTrue();
    assertThat(view.joint()).isFalse();
    assertThat(view.members()).extracting(RaftMember::memberId).hasSize(2);
    assertThat(view.fenced()).containsExactly(fence);
    assertThat(view.membershipVersion()).isEqualTo(7L);
    assertThat(told.get(idOf(caller)).getLast()).isEqualTo(view);
  }

  @Test
  void shouldTellAForcedConfigurationOnlyOnceItIsStored() {
    // given three voters, and a listener of a voter that notes what is stored when it is told
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var caller = followersOf(cluster, leader).getFirst();
    final var storedWhenTold = new CopyOnWriteArrayList<List<Long>>();
    caller.addConfigurationListener(
        view -> {
          final var stored = caller.getContext().getMetaStore().loadConfiguration();
          storedWhenTold.add(List.of(view.index(), stored == null ? -1L : stored.index()));
        });

    // when it forces a configuration
    final var members =
        List.of(
            member(idOf(caller), Type.ACTIVE, 0L),
            member(idOf(followersOf(cluster, leader).getLast()), Type.ACTIVE, 0L));
    caller
        .forceConfigure(members, List.of(new FencedMember(idOf(leader), 0L)), 7L)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();

    // then the listener was told of it after it was stored, so a restart keeps what it was told
    final var forcedIndex = caller.configuration().join().index();
    assertThat(storedWhenTold).contains(List.of(forcedIndex, forcedIndex));
    assertThat(storedWhenTold)
        .filteredOn(told -> told.getFirst() == forcedIndex)
        .allSatisfy(told -> assertThat(told.getLast()).isEqualTo(forcedIndex));
  }

  @Test
  void shouldAnswerTheReadsOfAListenerBeforeItReturns() {
    // given a listener that reads the server that calls it
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var caller = followersOf(cluster, leader).getFirst();
    final var readWhenTold = new CopyOnWriteArrayList<List<Object>>();
    caller.addConfigurationListener(
        view -> {
          final var configuration = caller.configuration();
          final var replication = caller.replicationState();
          readWhenTold.add(
              List.of(
                  configuration.isDone() && replication.isDone(),
                  view.index(),
                  configuration.getNow(null).index()));
        });

    // when its configuration changes
    final var members =
        List.of(
            member(idOf(caller), Type.ACTIVE, 0L),
            member(idOf(followersOf(cluster, leader).getLast()), Type.ACTIVE, 0L));
    caller.forceConfigure(members, List.of(), 7L).orTimeout(30, TimeUnit.SECONDS).join();

    // then both reads were answered on the spot, with the configuration that it was told of: a
    // read that waited for the Raft thread would wait for the listener that waits for it
    final var forcedIndex = caller.configuration().join().index();
    assertThat(readWhenTold).contains(List.of(true, forcedIndex, forcedIndex));
    assertThat(readWhenTold).allSatisfy(read -> assertThat(read.getFirst()).isEqualTo(true));
  }

  @Test
  void shouldNotTellAListenerAddedLaterOfAConfigurationThatDidNotChange() {
    // given three voters that started without any listener, and a committed configuration
    final var ids = new MemberId[] {ID1, ID2, ID3};
    final var cluster = new LinkedList<RaftServer>();
    for (final var id : ids) {
      final var others =
          java.util.Arrays.stream(ids).filter(other -> !other.equals(id)).toArray(MemberId[]::new);
      cluster.add(createServer(id, true, others));
    }
    CompletableFuture.allOf(
            cluster.stream().map(server -> server.bootstrap(ids)).toArray(CompletableFuture[]::new))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    final var leader = awaitLeader(cluster);

    // when a listener is added and the same committed configuration is committed again, as the
    // callers of commitCurrentConfiguration may do repeatedly
    final var toldLate = new CopyOnWriteArrayList<RaftConfigurationView>();
    leader.addConfigurationListener(toldLate::add);
    onRaftThread(
        leader,
        () -> {
          leader.getContext().getCluster().commitCurrentConfiguration();
          return null;
        });

    // then it is not told of a configuration that is the same as the one before
    assertThat(toldLate).isEmpty();
  }

  @Test
  void shouldRecordTheAnswerThatCommitsAConfigurationBeforeTellingTheListener() {
    // given a leader with a listener that reads the replication state when it is told of a commit,
    // and again as soon as the Raft thread is done with the answer that committed it
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    final var committedIndex = new AtomicReference<Long>();
    final var whenTold = new AtomicReference<List<MemberReplicationState>>();
    final var afterwards = new CompletableFuture<List<MemberReplicationState>>();
    final var armed = new java.util.concurrent.atomic.AtomicBoolean();
    leader.addConfigurationListener(
        view -> {
          if (armed.get() && view != null && view.committed() && committedIndex.get() == null) {
            committedIndex.set(view.index());
            whenTold.set(leader.replicationState().join());
            // the time that the Raft thread takes before it is done with the answer
            try {
              Thread.sleep(20);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            leader
                .getContext()
                .getThreadContext()
                .execute(() -> afterwards.complete(leader.replicationState().join()));
          }
        });
    armed.set(true);

    // when a change that removes a voter commits on the answer of a follower
    final var members =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(followers.getFirst()), Type.ACTIVE, 0L));
    sendReconfigure(leader, members, List.of(), 4L).orTimeout(30, TimeUnit.SECONDS).join();

    // then the listener already had the time of the answer that made it commit: the Raft thread
    // does not record that time after the listener ran
    final var after = afterwards.orTimeout(10, TimeUnit.SECONDS).join();
    final var committers =
        whenTold.get().stream()
            .filter(state -> state.matchIndex() >= committedIndex.get())
            .toList();
    assertThat(committers).isNotEmpty();
    for (final var committer : committers) {
      assertThat(after.stream().filter(state -> state.memberId().equals(committer.memberId())))
          .extracting(MemberReplicationState::lastResponseTime)
          .containsExactly(committer.lastResponseTime());
    }
  }

  @Test
  void shouldGiveTheReplicationStateOfEachMemberOnTheLeaderOnly() {
    // given three voters and a leader that replicated an entry to them
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();

    // then the leader knows the match index and the last answer of each of them
    Awaitility.await("the leader heard from both followers")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(leader.replicationState().join())
                    .extracting(MemberReplicationState::memberId)
                    .containsExactlyInAnyOrder(
                        idOf(followers.getFirst()), idOf(followers.getLast())));
    Awaitility.await("both followers have a match index and an answer")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(leader.replicationState().join())
                    .allSatisfy(
                        state -> {
                          assertThat(state.incarnation()).isZero();
                          assertThat(state.matchIndex()).isPositive();
                          assertThat(state.lastResponseTime()).isPositive();
                        }));

    // and a server that is not the leader has none
    // (a follower that won an election while the test ran is a leader, and is skipped)
    for (final var follower : followers) {
      final var roleBefore = follower.getRole();
      final var state = follower.replicationState().join();
      if (roleBefore == Role.FOLLOWER && follower.getRole() == Role.FOLLOWER) {
        assertThat(state).isEmpty();
      }
    }
  }

  @Test
  void shouldKeepTheMatchIndexAndNotMoveTheTimeOfTheLastAnswerOfAMemberThatStoppedAnswering() {
    // given a leader that replicated to both followers
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    final var silent = idOf(followers.getFirst());
    final var other = idOf(followers.getLast());
    appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();
    Awaitility.await("the follower that goes silent has the entry")
        .atMost(Duration.ofSeconds(10))
        .until(() -> stateOf(leader, silent).matchIndex() > 0);

    // when it stops answering and the leader appends another entry
    protocolFactory.partition(silent);
    // an answer that it sent before is no longer on its way once the other follower answered a
    // request that the leader sent after it
    final var otherAtPartition = stateOf(leader, other);
    Awaitility.await("the other follower answered after the partition")
        .atMost(Duration.ofSeconds(10))
        .until(
            () -> stateOf(leader, other).lastResponseTime() > otherAtPartition.lastResponseTime());
    // a request that it took before the partition is answered once its thread ran, and the leader
    // has the answer once its own thread ran after that
    onRaftThread(followers.getFirst(), () -> null);
    onRaftThread(leader, () -> null);
    final var before = stateOf(leader, silent);
    final var otherBefore = stateOf(leader, other);
    appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();

    // then the leader keeps what it knew of it, while the answers of the other move on
    Awaitility.await("the other follower answered again")
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                stateOf(leader, other).lastResponseTime() > otherBefore.lastResponseTime()
                    && stateOf(leader, other).matchIndex() > otherBefore.matchIndex());
    Awaitility.await("the silent follower stays as it was")
        .during(Duration.ofSeconds(2))
        .atMost(Duration.ofSeconds(10))
        .until(() -> stateOf(leader, silent).equals(before));
  }

  @Test
  void shouldCompleteTheReadsOfAServerThatWasShutDown() {
    // given a server that was shut down
    final var cluster = startCluster(true, ID1, ID2, ID3);
    awaitLeader(cluster);
    final var server = cluster.getFirst();
    server.shutdown().join();

    // when the configuration and the replication state are read
    final var configuration = server.configuration();
    final var replication = server.replicationState();

    // then both reads complete, so that a reader that waits for them does not hang
    Awaitility.await("the reads complete")
        .atMost(Duration.ofSeconds(5))
        .until(() -> configuration.isDone() && replication.isDone());
  }

  @Test
  void shouldCompleteReadsSubmittedOnEitherSideOfShutdown() throws Exception {
    // given a running server whose Raft thread is busy
    final var server = createServer(ID1, true, ID2);
    server.startWithoutConfiguration().orTimeout(5, TimeUnit.SECONDS).join();
    final var busy = new CompletableFuture<Void>();
    final var release = new CompletableFuture<Void>();
    server
        .getContext()
        .getThreadContext()
        .execute(
            () -> {
              busy.complete(null);
              release.orTimeout(10, TimeUnit.SECONDS).join();
            });
    try {
      busy.get(5, TimeUnit.SECONDS);
      // when shutdown is queued between two reads
      final var before = server.replicationState();
      final var shutdown = server.shutdown();
      final var after = server.configuration();
      final var replication = server.replicationState();
      release.complete(null);

      // then the earlier read completes and later reads fail instead of being silently dropped
      assertThat(before.get(5, TimeUnit.SECONDS)).isEmpty();
      shutdown.get(5, TimeUnit.SECONDS);
      assertThat(after).isCompletedExceptionally();
      assertThat(replication).isCompletedExceptionally();
    } finally {
      release.complete(null);
    }
  }

  @Test
  void shouldIsolateBothMemberSetsFromTheirSourcesAndReaders() {
    // given the same mutable members are used to build a joint view
    final var source = new DefaultRaftMember(ID1, Type.ACTIVE, Instant.now(), 7);
    final var view =
        new RaftConfigurationView(
            2, 1, false, false, List.of(source), List.of(source), List.of(), 1);
    final var hash = view.hashCode();

    // when the source changes and a reader also mutates a returned member
    source.update(Type.PASSIVE, Instant.now());
    ((DefaultRaftMember) view.members().iterator().next()).update(Type.INACTIVE, Instant.now());
    ((DefaultRaftMember) view.oldMembers().iterator().next()).update(Type.INACTIVE, Instant.now());

    // then the view remains stable for other readers
    assertThat(view.members()).extracting(RaftMember::getType).containsExactly(Type.ACTIVE);
    assertThat(view.oldMembers()).extracting(RaftMember::getType).containsExactly(Type.ACTIVE);
    assertThat(view.hashCode()).isEqualTo(hash);
    assertThat(source.getType()).isEqualTo(Type.PASSIVE);
  }

  @Test
  void shouldTellApartViewsWhoseMembersDifferInTypeOrIncarnation() {
    // given the view of a configuration
    final var before =
        new RaftConfigurationView(
            5L, 2L, true, false, List.of(member(ID1, Type.ACTIVE, 0L)), List.of(), List.of(), 1L);

    // when the member is replaced by its next incarnation, or demoted
    final var replaced =
        new RaftConfigurationView(
            5L, 2L, true, false, List.of(member(ID1, Type.ACTIVE, 1L)), List.of(), List.of(), 1L);
    final var demoted =
        new RaftConfigurationView(
            5L, 2L, true, false, List.of(member(ID1, Type.PASSIVE, 0L)), List.of(), List.of(), 1L);

    // then a reader that compares the views sees the change
    assertThat(replaced).isNotEqualTo(before);
    assertThat(demoted).isNotEqualTo(before);
  }

  private MemberReplicationState stateOf(final RaftServer leader, final MemberId member) {
    return leader.replicationState().join().stream()
        .filter(state -> state.memberId().equals(member))
        .findFirst()
        .orElseThrow();
  }

  private List<RaftServer> followersOf(final List<RaftServer> cluster, final RaftServer leader) {
    return cluster.stream()
        .filter(server -> server != leader)
        .sorted(java.util.Comparator.comparing(server -> idOf(server).id()))
        .toList();
  }

  private static RaftMember member(final MemberId id, final Type type, final long incarnation) {
    return new DefaultRaftMember(id, type, Instant.now(), incarnation);
  }

  private static MemberId idOf(final RaftServer server) {
    return server.cluster().getLocalMember().memberId();
  }

  private List<RaftServer> startCluster(final boolean systemPartition, final MemberId... ids) {
    final var created = new LinkedList<RaftServer>();
    for (final var id : ids) {
      final var others =
          java.util.Arrays.stream(ids).filter(other -> !other.equals(id)).toArray(MemberId[]::new);
      final var server = createServer(id, systemPartition, others);
      final var views = new CopyOnWriteArrayList<RaftConfigurationView>();
      told.put(id, views);
      server.addConfigurationListener(views::add);
      created.add(server);
    }
    CompletableFuture.allOf(
            created.stream().map(server -> server.bootstrap(ids)).toArray(CompletableFuture[]::new))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    return created;
  }

  private RaftServer awaitLeader(final List<RaftServer> candidates) {
    final var leader = RaftTestLeader.await(candidates);
    appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();
    return leader;
  }

  private CompletableFuture<ReconfigureResponse> sendReconfigure(
      final RaftServer leader,
      final List<RaftMember> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    final var configuration =
        onRaftThread(leader, () -> leader.getContext().getCluster().getConfiguration());
    return protocolFactory
        .newServerProtocol(MemberId.from("test-client-" + System.nanoTime()))
        .reconfigure(
            idOf(leader),
            ReconfigureRequest.builder()
                .withIndex(configuration.index())
                .withTerm(
                    onRaftThread(
                        leader, () -> leader.getContext().getCluster().getConfigurationTerm()))
                .withMembers(members)
                .withFenced(fenced)
                .withMembershipVersion(membershipVersion)
                .from(idOf(leader).id())
                .build());
  }

  private RaftServer createServer(
      final MemberId id, final boolean systemPartition, final MemberId... others) {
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
    // a leader that cannot reach the others does not step down while the test looks
    partitionConfig.setMaxQuorumResponseTimeout(Duration.ofMinutes(10));
    partitionConfig.setSystemPartition(systemPartition);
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
