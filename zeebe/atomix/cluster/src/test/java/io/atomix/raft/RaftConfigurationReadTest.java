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
import io.atomix.raft.cluster.RaftConfigurationView.Member;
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
import io.atomix.raft.storage.system.Configuration;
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
import java.util.function.Consumer;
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
  private static final long FROM_OWN_CONFIGURATION = -1L;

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
          .extracting(Member::id, Member::type, Member::incarnation)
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
  void shouldTellTheInitialConfigurationFirstToASingleVoter() {
    // when a single voter starts with its initial configuration and becomes leader at once
    startCluster(true, ID1);

    // then its listener was told of the initial configuration before the entry of the leader
    final var first = told.get(ID1).getFirst();
    assertThat(first.index()).isZero();
    assertThat(first.committed()).isTrue();
    assertThat(first.members())
        .extracting(Member::id, Member::type)
        .containsExactly(tuple(ID1, Type.ACTIVE));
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
        .extracting(Member::id)
        .containsExactlyInAnyOrder(idOf(leader), staying);
    assertThat(joint.oldMembers()).extracting(Member::id).containsExactlyInAnyOrder(ID1, ID2, ID3);
    assertThat(told.get(idOf(leader)).getLast()).isEqualTo(joint);

    // and when the others answer again, the configuration that ends the joint phase commits
    followers.forEach(follower -> protocolFactory.heal(idOf(follower)));
    assertThat(response.orTimeout(30, TimeUnit.SECONDS).join().status()).isEqualTo(Status.OK);
    final var committed = leader.configuration().join();
    assertThat(committed.committed()).isTrue();
    assertThat(committed.joint()).isFalse();
    assertThat(committed.members())
        .extracting(Member::id)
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
    // no election, which would leave the forced configuration before it is asserted
    cluster.forEach(voter -> voter.disallowCampaigning().join());
    caller
        .forceConfigure(members, List.of(fence), 7L, FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();

    // then the read and the listener give a forced, committed configuration
    final var view = caller.configuration().join();
    assertThat(view.forced()).isTrue();
    assertThat(view.committed()).isTrue();
    assertThat(view.joint()).isFalse();
    assertThat(view.members()).extracting(Member::id).hasSize(2);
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
    // no election, which would leave the forced configuration before it is asserted
    cluster.forEach(voter -> voter.disallowCampaigning().join());
    caller
        .forceConfigure(
            members, List.of(new FencedMember(idOf(leader), 0L)), 7L, FROM_OWN_CONFIGURATION)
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
    // no election, which would leave the forced configuration before it is asserted
    cluster.forEach(voter -> voter.disallowCampaigning().join());
    caller
        .forceConfigure(members, List.of(), 7L, FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();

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
  void shouldTellTheStoredConfigurationFirstAfterARestart() {
    // given three voters, of which a follower committed the entry of the first leader
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var id = idOf(follower);
    Awaitility.await("the follower committed the entry of the first leader")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              final var view = follower.configuration().join();
              assertThat(view.committed()).isTrue();
              assertThat(view.index()).isPositive();
            });
    final var stored = follower.configuration().join();

    // when it restarts with its storage, and a listener is added before it starts
    follower.shutdown().join();
    servers.remove(follower);
    final var restarted = createServer(id, true, ID1, ID2, ID3);
    final var views = new CopyOnWriteArrayList<RaftConfigurationView>();
    restarted.addConfigurationListener(views::add);
    restarted.bootstrap(ID1, ID2, ID3).orTimeout(30, TimeUnit.SECONDS).join();

    // then the listener is told of the stored configuration first, as committed
    assertThat(views).isNotEmpty();
    assertThat(views.getFirst()).isEqualTo(stored);
    assertThat(views.getFirst().committed()).isTrue();
  }

  @Test
  void shouldTellTheOtherListenersWhenAListenerFailsAndNotARemovedOne() {
    // given three voters, and on the leader a failing listener before a recording one, and a
    // listener that was removed
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    final var recorded = new CopyOnWriteArrayList<RaftConfigurationView>();
    final var removedTold = new CopyOnWriteArrayList<RaftConfigurationView>();
    final Consumer<RaftConfigurationView> removed = removedTold::add;
    leader.addConfigurationListener(
        view -> {
          throw new IllegalStateException("expected");
        });
    leader.addConfigurationListener(recorded::add);
    leader.addConfigurationListener(removed);
    leader.removeConfigurationListener(removed);

    // when a change removes a voter
    final var members =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(followers.getFirst()), Type.ACTIVE, 0L));
    final var response = sendReconfigure(leader, members, List.of(), 4L);

    // then the change commits, and the recording listener is told of it, but not the removed one
    assertThat(response.orTimeout(30, TimeUnit.SECONDS).join().status()).isEqualTo(Status.OK);
    final var committed = leader.configuration().join();
    assertThat(committed.committed()).isTrue();
    assertThat(committed.joint()).isFalse();
    assertThat(committed.membershipVersion()).isEqualTo(4L);
    assertThat(recorded).isNotEmpty();
    assertThat(recorded.getLast()).isEqualTo(committed);
    assertThat(removedTold).isEmpty();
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
  void shouldTellTheRestoredConfigurationWhenAConfigurationWithoutAnEntryIsDropped() {
    // given a follower that took a configuration whose entry is not in its log
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var views =
        onRaftThread(
            follower,
            () -> {
              final var context = follower.getContext();
              final var clusterContext = context.getCluster();
              final var lastIndex = context.getLog().getLastIndex();
              clusterContext.configure(
                  configuration(
                      lastIndex + 5,
                      context.getTerm(),
                      clusterContext.getConfiguration(),
                      false,
                      1));
              final var ahead = clusterContext.configurationView();

              // when it drops that configuration
              clusterContext.dropConfigurationsWithoutLogEntry(lastIndex);
              return List.of(
                  ahead, clusterContext.configurationView(), told.get(idOf(follower)).getLast());
            });

    // then the listener was told of the dropped configuration, and then of the earlier one that
    // it went back to
    final var ahead = views.get(0);
    final var restored = views.get(1);
    assertThat(told.get(idOf(follower))).contains(ahead);
    assertThat(restored.index()).isLessThan(ahead.index());
    assertThat(restored.committed()).isTrue();
    assertThat(views.get(2)).isEqualTo(restored);
  }

  @Test
  void shouldKeepAStoredForcedConfigurationCommittedWhenANewerOneWithoutAnEntryIsDropped() {
    // given a follower with a forced configuration ahead of its commit index
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    cluster.forEach(voter -> voter.disallowCampaigning().join());
    final var follower = followersOf(cluster, leader).getFirst();

    // when it drops a newer configuration whose entry is gone
    final var restored = restoreStoredConfigurationAheadOfCommit(follower, true);

    // then it reports the forced configuration that it went back to as committed
    assertThat(restored.forced()).isTrue();
    assertThat(restored.committed()).isTrue();
    assertThat(told.get(idOf(follower)).getLast()).isEqualTo(restored);
  }

  @Test
  void shouldKeepAStoredConfigurationCommittedWhenTheCommitIndexIsBehindIt() {
    // given a follower that stored a configuration ahead of its commit index, as a crash between
    // the store of the configuration and the store of the commit index leaves it (a data
    // partition, as the system partition does not store a configuration without its entry)
    final var cluster = startCluster(false, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    cluster.forEach(voter -> voter.disallowCampaigning().join());
    final var follower = followersOf(cluster, leader).getFirst();

    // when it drops a newer configuration whose entry is gone
    final var restored = restoreStoredConfigurationAheadOfCommit(follower, false);

    // then it reports the stored configuration that it went back to as committed
    assertThat(restored.forced()).isFalse();
    assertThat(restored.committed()).isTrue();
    assertThat(told.get(idOf(follower)).getLast()).isEqualTo(restored);
  }

  private RaftConfigurationView restoreStoredConfigurationAheadOfCommit(
      final RaftServer follower, final boolean force) {
    return onRaftThread(
        follower,
        () -> {
          final var context = follower.getContext();
          final var clusterContext = context.getCluster();
          final var lastIndex = context.getLog().getLastIndex();
          final var storedIndex = Math.max(lastIndex, context.getCommitIndex()) + 2;
          clusterContext.configure(
              configuration(
                  storedIndex, context.getTerm(), clusterContext.getConfiguration(), force, 1));
          // a forced configuration is stored at once, another one is stored here
          clusterContext.commitCurrentConfiguration();
          assertThat(context.getMetaStore().loadConfiguration().index()).isEqualTo(storedIndex);
          clusterContext.configure(
              configuration(
                  storedIndex + 3, context.getTerm(), clusterContext.getConfiguration(), false, 1));
          clusterContext.dropConfigurationsWithoutLogEntry(lastIndex);
          final var restored = clusterContext.configurationView();
          assertThat(restored.index()).isEqualTo(storedIndex);
          return restored;
        });
  }

  private static Configuration configuration(
      final long index,
      final long term,
      final Configuration current,
      final boolean force,
      final long versionIncrement) {
    return new Configuration(
        index,
        term,
        System.currentTimeMillis(),
        current.newMembers(),
        List.of(),
        force,
        current.fenced(),
        current.membershipVersion() + versionIncrement);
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
