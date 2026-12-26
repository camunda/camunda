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
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.AbstractRaftRequest;
import io.atomix.raft.protocol.AbstractRaftResponse;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.InstallRequest;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.PollResponse;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.snapshot.InMemorySnapshot;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.snapshot.impl.SnapshotChunkImpl;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.system.Configuration;
import io.camunda.zeebe.snapshots.SnapshotChunkReader;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The fence list of the system partition keeps a removed or replaced replica out for good: the
 * members reject its requests without a term update, the leader sends it no entries but the
 * committed configuration as a notice, and the replica becomes inactive and calls its fenced
 * listener. The members of a data partition keep their behavior, whatever the fence list says.
 */
final class RaftFencingTest {

  private static final long HEARTBEAT_MS = 100;

  // Incarnations are random 64-bit numbers, not ordered and not counted up. Incarnation 0 is the
  // one
  // of the members of the initial configuration.
  private static final long FENCED_INCARNATION = 0x5A3C91E27D04B6F1L;
  private static final long NEXT_INCARNATION = 0x1F6E83A9C25D0B47L;
  private static final long EARLIER_INCARNATION = 0x7B20D4C839E1A56CL;

  private final MemberId id1 = MemberId.from("1");
  private final MemberId id2 = MemberId.from("2");
  private final MemberId id3 = MemberId.from("3");
  // a member that is not a server of the test, and the sender of the requests that it makes
  private final MemberId id9 = MemberId.from("9");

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
  void shouldRejectAnInstallRequestOfAFencedIncarnationWithoutUpdatingTheTerm() {
    // given a cluster whose committed configuration fences an incarnation of member 9
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    reconfigure(leader, cluster, List.of(new FencedMember(id9, FENCED_INCARNATION)), 1L);
    final var follower = followersOf(cluster, leader).getFirst();
    Awaitility.await("the follower knows the fence entry is committed")
        .atMost(Duration.ofSeconds(5))
        .until(
            () ->
                onRaftThread(
                    follower,
                    () ->
                        follower.getContext().getCluster().isConfigurationCommitted()
                            && configurationOf(follower)
                                .fenced()
                                .contains(new FencedMember(id9, FENCED_INCARNATION))));
    final var termBefore = follower.getTerm();
    final var sender = protocolFactory.newServerProtocol(id9);

    // when member 9 of the fenced incarnation sends a snapshot chunk with a higher term
    final var install =
        InstallRequest.builder()
            .withCurrentTerm(termBefore + 10)
            .withLeader(id9)
            .withIndex(1)
            .withTerm(1)
            .withVersion(1)
            .withChunkId(ByteBuffer.wrap(new byte[] {1}))
            .withNextChunkId(null)
            .withData(ByteBuffer.wrap(new byte[] {1}))
            .withInitial(true)
            .withComplete(true)
            .build();
    final var answer =
        sender
            .install(idOf(follower), stamped(install, FENCED_INCARNATION))
            .orTimeout(5, TimeUnit.SECONDS)
            .exceptionally(e -> null)
            .join();

    // then the term of the follower did not change, and the request was rejected as fenced
    assertThat(follower.getTerm()).isEqualTo(termBefore);
    assertThat(answer).isNotNull();
    assertThat(answer.error().type()).isEqualTo(RaftError.Type.FENCED);
  }

  @Test
  void shouldRejectAnOffThreadInstallBeforeChangingTheLeaderTerm() {
    // given
    final var leader = createServer(id1, true, List.of(id2));
    leader.bootstrap(id1).orTimeout(10, TimeUnit.SECONDS).join();
    final var term = leader.getTerm();
    final var snapshot =
        InMemorySnapshot.newPersistedSnapshot(
            id2.nodeIdx(), 1L, term, 1, new TestSnapshotStore(new AtomicReference<>()));
    try (final var reader = snapshot.newChunkReader()) {
      final var install = nextChunk(id2, snapshot, reader, true).withCurrentTerm(term + 1).build();

      // when the role is called directly from outside the Raft thread
      assertThatThrownBy(() -> leader.getContext().getRaftRole().onInstall(install))
          .isInstanceOf(IllegalStateException.class);

      // then
      assertThat(leader.getTerm()).isEqualTo(term);
      assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    }
  }

  @Test
  void shouldStepDownAndFinishTheSnapshotOnlyForTheUnfencedIncarnation() {
    // given a cluster whose voters have all replaced their initial incarnations
    final var cluster = startClusterWithReplacedVoters();
    final var leader = awaitLeader(cluster);
    final var successor = followersOf(cluster, leader).getFirst();
    final var successorId = idOf(successor);
    final var sender = successor.getContext().getProtocol();
    final var term = leader.getTerm();
    final var index = onRaftThread(leader, () -> leader.getContext().getLog().getLastIndex()) + 1;
    final var snapshot =
        InMemorySnapshot.newPersistedSnapshot(
            successorId.nodeIdx(),
            index,
            term - 1,
            2,
            new TestSnapshotStore(new AtomicReference<>()));

    try (final var reader = snapshot.newChunkReader()) {
      // when the fenced incarnation claims the higher term
      final var first = nextChunk(successorId, snapshot, reader, true);
      final var old = stamped(first.withCurrentTerm(term + 1).build(), 0L);
      final var rejected = successor.getContext().getTransportProtocol().install(idOf(leader), old);

      // then the rejection happens before the leader changes its term or role
      assertThat(errorTypeOf(rejected)).isEqualTo(RaftError.Type.FENCED);
      assertThat(leader.getTerm()).isEqualTo(term);
      assertThat(leader.getRole()).isEqualTo(Role.LEADER);

      // when the current incarnation sends a stale request, the leader stays in charge
      final var stale = first.withCurrentTerm(term - 1).build();
      assertThat(errorTypeOf(sender.install(idOf(leader), stale)))
          .isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
      assertThat(leader.getTerm()).isEqualTo(term);
      assertThat(leader.getRole()).isEqualTo(Role.LEADER);

      // when the current incarnation sends the snapshot in the higher term
      final var current = first.withCurrentTerm(term + 1).build();
      assertThat(errorTypeOf(sender.install(idOf(leader), current))).isNull();
      assertThat(leader.getRole()).isEqualTo(Role.FOLLOWER);
      final var last =
          nextChunk(successorId, snapshot, reader, false).withCurrentTerm(term + 1).build();
      assertThat(errorTypeOf(sender.install(idOf(leader), last))).isNull();
    }

    // then the follower owns the transfer from the first chunk through completion
    assertThat(leader.getTerm()).isEqualTo(term + 1);
    assertThat(onRaftThread(leader, () -> leader.getContext().getLeader().memberId()))
        .isEqualTo(successorId);
    assertThat(onRaftThread(leader, leader.getContext()::getCurrentSnapshotIndex)).isEqualTo(index);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldInstallAHigherTermSnapshotBeforeCampaigningAgainAsTheOnlyVoter(
      final boolean senderKnownAsPassive) {
    // given the next leader is passive or missing in the local configuration
    final var sender = protocolFactory.newServerProtocol(id2);
    final var server = createServer(id1, true, List.of(id2));
    final var members =
        senderKnownAsPassive
            ? Map.of(id1, Type.ACTIVE, id2, Type.PASSIVE)
            : Map.of(id1, Type.ACTIVE);
    server.bootstrap(members).orTimeout(10, TimeUnit.SECONDS).join();
    assertThat(server.getRole()).isEqualTo(Role.LEADER);
    final var term = server.getTerm() + 1;
    final var index = onRaftThread(server, () -> server.getContext().getLog().getLastIndex()) + 1;
    final var snapshot =
        InMemorySnapshot.newPersistedSnapshot(
            id2.nodeIdx(), index, term, 2, new TestSnapshotStore(new AtomicReference<>()));

    try (final var reader = snapshot.newChunkReader()) {
      // when the first chunk makes the sole voter step down
      final var first = nextChunk(id2, snapshot, reader, true).withCurrentTerm(term).build();
      assertThat(errorTypeOf(sender.install(id1, first))).isNull();

      // then a retransmitted chunk keeps the transfer alive past the maximum election timeout
      Awaitility.await("the snapshot sender is still in contact")
          .during(server.getContext().getElectionTimeout().multipliedBy(2))
          .untilAsserted(
              () -> {
                assertThat(errorTypeOf(sender.install(id1, first))).isNull();
                assertThat(server.getRole()).isEqualTo(Role.FOLLOWER);
                assertThat(server.getTerm()).isEqualTo(term);
              });
      final var last = nextChunk(id2, snapshot, reader, false).withCurrentTerm(term).build();
      assertThat(errorTypeOf(sender.install(id1, last))).isNull();
      assertThat(onRaftThread(server, server.getContext()::getCurrentSnapshotIndex))
          .isEqualTo(index);
    }

    // and the normal election timer lets it recover when the sender falls silent
    Awaitility.await("the sole voter can campaign again")
        .untilAsserted(
            () -> {
              assertThat(server.getRole()).isEqualTo(Role.LEADER);
              assertThat(server.getTerm()).isGreaterThan(term);
            });
  }

  @Test
  void shouldNotLetAFencedIncarnationJoinTheConfigurationAgain() {
    // given a cluster whose committed configuration fences an incarnation of member 9
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    reconfigure(leader, cluster, List.of(new FencedMember(id9, FENCED_INCARNATION)), 1L);
    try (final var meta = storage(id9).openMetaStore()) {
      meta.storeIncarnation(FENCED_INCARNATION);
    }
    final var joiner = createServer(id9, true, List.of(idOf(leader)));
    final var called = new AtomicInteger();
    joiner.addFencedListener(called::incrementAndGet);

    // when member 9 of the fenced incarnation asks to join as a voter
    final var join = joiner.join(Type.ACTIVE, List.of(idOf(leader)));

    // then the joiner acts on the rejection of its own request
    assertThat(join).failsWithin(Duration.ofSeconds(5));
    assertThat(called).hasValue(1);
    assertThat(joiner.getRole()).isEqualTo(Role.INACTIVE);
    final var members = onRaftThread(leader, () -> configurationOf(leader).allMembers());
    assertThat(members)
        .noneMatch(
            member -> member.memberId().equals(id9) && member.incarnation() == FENCED_INCARNATION);
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, FENCED_INCARNATION})
  void shouldRejectAJoinForwardedByANewerIncarnationOfTheSameMember(final long oldIncarnation) {
    // given a passive replica that knows the leader but has not learned the fence yet
    final var leader = createServer(id1, true, List.of(id2));
    leader.bootstrap(id1).orTimeout(10, TimeUnit.SECONDS).join();
    try (final var meta = storage(id2).openMetaStore()) {
      meta.storeIncarnation(NEXT_INCARNATION);
    }
    final var replica = createServer(id2, true, List.of(id1));
    replica.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(id1, Type.ACTIVE, Instant.now(), 0L),
            new DefaultRaftMember(id2, Type.PASSIVE, Instant.now(), NEXT_INCARNATION));
    reconfigureMembers(leader, members, List.of(), 1L);
    Awaitility.await()
        .until(() -> onRaftThread(replica, () -> replica.getContext().getLeader() != null));
    ((TestRaftServerProtocol) leader.getContext().getTransportProtocol()).disconnect(id2);
    reconfigureMembers(leader, members, List.of(new FencedMember(id2, oldIncarnation)), 2L);

    // when a delayed join from the previous incarnation reaches the new replica
    final var join =
        JoinRequest.builder()
            .withJoiningMember(
                new DefaultRaftMember(id2, Type.PASSIVE, Instant.now(), oldIncarnation))
            .build();
    final var response =
        protocolFactory.newServerProtocol(id9).join(id2, stamped(join, oldIncarnation));

    // then the leader rejects the original sender and the forwarding replica stays passive
    assertThat(errorTypeOf(response)).isEqualTo(RaftError.Type.FENCED);
    assertThat(replica.getRole()).isEqualTo(Role.PASSIVE);
  }

  @Test
  void shouldCommitTheRemovalOfAVoterThatTheOldMembersNeedForAQuorumAndFenceItAtTheEnd() {
    // given a cluster of two voters, the leader and one follower
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    final var kept = followers.get(0);
    reconfigure(leader, List.of(leader, kept), List.of(), 1L);

    // when the follower is removed, the old quorum still needs its vote
    final var fenced = onRaftThread(leader, () -> List.copyOf(configurationOf(leader).fenced()));
    final var premature = new ArrayList<>(fenced);
    premature.add(new FencedMember(idOf(kept), 0L));
    assertThat(errorTypeOf(reconfigureAsync(leader, List.of(leader), premature, 2L)))
        .isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    final var removal = reconfigureAsync(leader, List.of(leader), fenced, 2L);

    // then the change commits, as the follower still answers until the joint configuration is left
    assertThat(removal)
        .succeedsWithin(Duration.ofSeconds(20))
        .satisfies(
            response -> {
              assertThat(response.status()).isEqualTo(Status.OK);
              assertThat(response.fenced()).containsExactlyInAnyOrderElementsOf(premature);
            });
  }

  @Test
  void shouldRejectPollVoteAppendAndConfigureOfAFencedIncarnationWithoutUpdatingTheTerm() {
    // given a leader whose committed configuration fences an incarnation of member 9
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var fence = new FencedMember(id9, FENCED_INCARNATION);
    reconfigure(leader, cluster, List.of(fence), 1L);
    final var termBefore = leader.getTerm();
    final var sender = protocolFactory.newServerProtocol(id9);
    final var higherTerm = termBefore + 10;

    // when member 9 of the fenced incarnation sends each kind of request with a higher term
    final var poll = sender.poll(idOf(leader), stamped(poll(higherTerm), FENCED_INCARNATION));
    final var vote = sender.vote(idOf(leader), stamped(vote(higherTerm), FENCED_INCARNATION));
    final var append = sender.append(idOf(leader), stamped(append(higherTerm), FENCED_INCARNATION));
    final var configure =
        sender.configure(idOf(leader), stamped(configure(higherTerm), FENCED_INCARNATION));

    // then each one is rejected as fenced, and the term did not change
    assertThat(errorTypeOf(poll)).isEqualTo(RaftError.Type.FENCED);
    assertThat(errorTypeOf(vote)).isEqualTo(RaftError.Type.FENCED);
    assertThat(errorTypeOf(append)).isEqualTo(RaftError.Type.FENCED);
    assertThat(errorTypeOf(configure)).isEqualTo(RaftError.Type.FENCED);
    assertThat(leader.getTerm()).isEqualTo(termBefore);
  }

  @Test
  void shouldNotRejectAnotherIncarnationOfAFencedMember() {
    // given a leader whose committed configuration fences an incarnation of member 9
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    reconfigure(leader, cluster, List.of(new FencedMember(id9, FENCED_INCARNATION)), 1L);
    final var sender = protocolFactory.newServerProtocol(id9);

    // when the new incarnation of member 9 sends requests
    final var poll = sender.poll(idOf(leader), stamped(poll(leader.getTerm()), NEXT_INCARNATION));
    final var vote = sender.vote(idOf(leader), stamped(vote(leader.getTerm()), NEXT_INCARNATION));
    final var append =
        sender.append(idOf(leader), stamped(append(leader.getTerm()), NEXT_INCARNATION));

    // then they are not rejected as fenced
    assertThat(errorTypeOf(poll)).isNotEqualTo(RaftError.Type.FENCED);
    assertThat(errorTypeOf(vote)).isNotEqualTo(RaftError.Type.FENCED);
    assertThat(errorTypeOf(append)).isNotEqualTo(RaftError.Type.FENCED);
  }

  @Test
  void shouldRejectAsIllegalMemberStateWhileTheFenceEntryIsNotCommitted() {
    // given a leader that cannot commit, as both followers are cut off, and that appended a
    // configuration with a fence entry
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    final var previous = new FencedMember(id9, EARLIER_INCARNATION);
    reconfigure(leader, cluster, List.of(previous), 1L);
    final var fence = new FencedMember(id9, FENCED_INCARNATION);
    final var sender = protocolFactory.newServerProtocol(id9);
    followers.forEach(follower -> protocolFactory.partition(idOf(follower)));
    final var reconfigured = reconfigureAsync(leader, cluster, List.of(previous, fence), 2L);
    Awaitility.await("the leader appended the configuration with the fence entry")
        .atMost(Duration.ofSeconds(5))
        .until(() -> onRaftThread(leader, () -> configurationOf(leader).fenced().contains(fence)));

    // when member 9 of the fenced incarnation sends a request
    final var uncommitted =
        sender.poll(idOf(leader), stamped(poll(leader.getTerm()), FENCED_INCARNATION));

    // then the error is the one that the sender ignores
    assertThat(errorTypeOf(uncommitted)).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(
            errorTypeOf(
                sender.poll(idOf(leader), stamped(poll(leader.getTerm()), EARLIER_INCARNATION))))
        .isEqualTo(RaftError.Type.FENCED);

    // and once the configuration commits, the error is FENCED
    followers.forEach(follower -> protocolFactory.heal(idOf(follower)));
    assertThat(reconfigured).succeedsWithin(Duration.ofSeconds(20));
    final var committed =
        sender.poll(idOf(leader), stamped(poll(leader.getTerm()), FENCED_INCARNATION));
    assertThat(errorTypeOf(committed)).isEqualTo(RaftError.Type.FENCED);
  }

  @Test
  void shouldIgnoreFencingInstructionsFromAFencedIncarnation() {
    // given a leader that has fenced member 9
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var context = leader.getContext();
    final var called = new AtomicInteger();
    leader.addFencedListener(called::incrementAndGet);
    reconfigure(leader, cluster, List.of(new FencedMember(id9, FENCED_INCARNATION)), 1L);
    final var sender = protocolFactory.newServerProtocol(id9);

    // when the fenced peer sends a notice and a rejection that both fence the leader
    final var notice =
        ConfigureRequest.builder()
            .withLeader(id9)
            .withTerm(leader.getTerm())
            .withIndex(10)
            .withTime(System.currentTimeMillis())
            .withNewMembers(
                List.of(new DefaultRaftMember(id9, Type.ACTIVE, Instant.now(), FENCED_INCARNATION)))
            .withFenced(List.of(new FencedMember(idOf(leader), 0)))
            .withCommitted(true)
            .build();
    final var answer = sender.configure(idOf(leader), stamped(notice, FENCED_INCARNATION));
    final var rejection =
        stampedResponse(
            PollResponse.builder()
                .withStatus(Status.ERROR)
                .withError(RaftError.Type.FENCED, "fenced")
                .build(),
            FENCED_INCARNATION);
    onRaftThread(leader, () -> context.responseError(id9, rejection, null));
    final var voter = idOf(followersOf(cluster, leader).getFirst());
    onRaftThread(leader, () -> context.responseError(voter, rejection, null));

    // then neither a fenced sender nor a mismatched responder can deactivate the leader
    assertThat(errorTypeOf(answer)).isEqualTo(RaftError.Type.FENCED);
    assertThat(called).hasValue(0);
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
  }

  @Test
  void shouldIgnoreTheResponseOfAFencedMemberAndTakeAFencedRejectionAsItsOwnFence() {
    // given a leader whose committed configuration fences an incarnation of member 9
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    reconfigure(leader, cluster, List.of(new FencedMember(id9, FENCED_INCARNATION)), 1L);
    final var context = leader.getContext();
    final var fencedListenerCalls = new AtomicInteger();
    context.addFencedListener(fencedListenerCalls::incrementAndGet);

    // when the answers of member 9 arrive, one of the fenced incarnation and one of the next
    final var fromFenced =
        onRaftThread(
            leader, () -> context.responseError(id9, pollResponse(FENCED_INCARNATION), null));
    final var fromNew =
        onRaftThread(
            leader, () -> context.responseError(id9, pollResponse(NEXT_INCARNATION), null));

    // then only the answer of the fenced incarnation counts as no answer
    assertThat(fromFenced).isNotNull();
    assertThat(fromNew).isNull();
    assertThat(fencedListenerCalls).hasValue(0);

    // and when another member says that this server is fenced, it becomes inactive
    final var rejection =
        onRaftThread(
            leader,
            () ->
                context.responseError(
                    id9,
                    stampedResponse(
                        PollResponse.builder()
                            .withStatus(Status.ERROR)
                            .withError(RaftError.Type.FENCED, "fenced")
                            .build(),
                        NEXT_INCARNATION),
                    null));
    assertThat(rejection).isNotNull();
    Awaitility.await("the member is inactive and the listener was called")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(leader.getRole()).isEqualTo(Role.INACTIVE);
              assertThat(fencedListenerCalls).hasValue(1);
            });
  }

  @Test
  void shouldBecomeInactiveAndCallTheListenerWhenTheLeaderSendsTheNotice() {
    // given a follower with a listener
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var called = new AtomicInteger();
    follower.addFencedListener(called::incrementAndGet);

    // when the leader removes the follower, the final configuration fences it
    final var remaining = new ArrayList<>(cluster);
    remaining.remove(follower);
    reconfigure(leader, remaining, List.of(), 1L);

    // then the follower learns it, from the commit or from the notice, and is inactive
    Awaitility.await("the follower is fenced")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              assertThat(follower.getRole()).isEqualTo(Role.INACTIVE);
              assertThat(called).hasValue(1);
            });
  }

  @Test
  void shouldNotCallTheListenerOfAMemberThatDoesNotKnowTheFenceEntryAndCallItWithTheNotice() {
    // given a follower that is cut off from the others
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var called = new AtomicInteger();
    follower.addFencedListener(called::incrementAndGet);
    protocolFactory.partition(idOf(follower));

    // when the others commit a configuration that fences it
    final var remaining = new ArrayList<>(cluster);
    remaining.remove(follower);
    reconfigure(leader, remaining, List.of(), 1L);

    // then it does not act on what it does not know
    Awaitility.await("the others had time to send notices")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(() -> assertThat(called).hasValue(0));
    assertThat(follower.getRole()).isNotEqualTo(Role.INACTIVE);

    // and when it can be reached again, the notice tells it
    protocolFactory.heal(idOf(follower));
    Awaitility.await("the follower got the notice")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              assertThat(follower.getRole()).isEqualTo(Role.INACTIVE);
              assertThat(called).hasValue(1);
            });
  }

  @Test
  void shouldSendTheNoticeAtMostOncePerHeartbeatIntervalAndNoEntries() {
    // given a leader that fences member 9, which records what it gets
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var recorder = new Recorder(protocolFactory.newServerProtocol(id9));
    reconfigure(leader, cluster, List.of(new FencedMember(id9, FENCED_INCARNATION)), 1L);

    // when the leader runs for a while
    Awaitility.await("member 9 got several notices")
        .atMost(Duration.ofSeconds(10))
        .until(() -> recorder.configures.size() >= 4);

    // then every request is the notice, and they are at least a heartbeat interval apart
    assertThat(recorder.appends).isEmpty();
    final var notices = List.copyOf(recorder.configures);
    assertThat(notices).allSatisfy(request -> assertThat(request.committed()).isTrue());
    assertThat(notices)
        .allSatisfy(
            request ->
                assertThat(request.fenced())
                    .containsExactly(new FencedMember(id9, FENCED_INCARNATION)));
    final var times = List.copyOf(recorder.configureTimes);
    for (int i = 1; i < times.size(); i++) {
      assertThat(times.get(i) - times.get(i - 1))
          .as("time between notice %d and %d", i - 1, i)
          .isGreaterThanOrEqualTo(HEARTBEAT_MS - 20);
    }
  }

  @Test
  void shouldNotReplicateToAFencedMemberThatIsStillInTheConfiguration() {
    // given a cluster of 1, 2 and a member 3 that records what it gets, which gets entries
    final var recorder = new Recorder(protocolFactory.newServerProtocol(id3));
    final var s1 = createServer(id1, true, List.of(id2, id3));
    final var s2 = createServer(id2, true, List.of(id1, id3));
    CompletableFuture.allOf(s1.bootstrap(id1, id2, id3), s2.bootstrap(id1, id2, id3))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    final var leader = awaitLeader(List.of(s1, s2));
    appendEntry(leader).join();
    Awaitility.await("member 3 gets appends while it is not fenced")
        .atMost(Duration.ofSeconds(10))
        .until(() -> !recorder.appends.isEmpty());

    // when a change makes it passive, a second one fences it, and a third keeps it fenced
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(id1, Type.ACTIVE, Instant.now(), 0L),
            new DefaultRaftMember(id2, Type.ACTIVE, Instant.now(), 0L),
            new DefaultRaftMember(id3, Type.PASSIVE, Instant.now(), 0L));
    reconfigureMembers(leader, members, List.of(), 1L);
    reconfigureMembers(leader, members, List.of(new FencedMember(id3, 0L)), 2L);
    recorder.clear();
    reconfigureMembers(leader, members, List.of(new FencedMember(id3, 0L)), 3L);
    appendEntry(leader).join();

    // then member 3 gets no entries any more, only the notice
    Awaitility.await("member 3 got the notice")
        .atMost(Duration.ofSeconds(10))
        .until(() -> !recorder.configures.isEmpty());
    Awaitility.await("no entries for a while")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(() -> assertThat(recorder.appends).isEmpty());
    assertThat(recorder.configures).allSatisfy(request -> assertThat(request.committed()).isTrue());
  }

  @Test
  void shouldKeepTheBehaviorOfADataPartitionWhateverItsFenceListSays() {
    // given a partition that is not the system partition, and a fence list with member 9
    final var cluster = startCluster(false);
    final var leader = awaitLeader(cluster);
    final var recorder = new Recorder(protocolFactory.newServerProtocol(id9));
    final var follower = followersOf(cluster, leader).getFirst();
    final var called = new AtomicInteger();
    follower.addFencedListener(called::incrementAndGet);
    final var remaining = new ArrayList<>(cluster);
    remaining.remove(follower);
    reconfigure(
        leader,
        remaining,
        List.of(new FencedMember(id9, FENCED_INCARNATION), new FencedMember(idOf(follower), 0L)),
        1L);
    final var sender = protocolFactory.newServerProtocol(MemberId.from("8"));

    // when member 9 sends a request and the leader runs for a while
    final var poll = sender.poll(idOf(leader), stamped(poll(leader.getTerm()), FENCED_INCARNATION));
    Awaitility.await("no notice and no fenced member")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () -> {
              assertThat(recorder.configures).isEmpty();
              assertThat(called).hasValue(0);
            });

    // then nothing is rejected as fenced
    assertThat(errorTypeOf(poll)).isNotEqualTo(RaftError.Type.FENCED);
    assertThat(follower.getRole()).isNotEqualTo(Role.INACTIVE);
  }

  @Test
  void shouldActOnAConfigurationThatFencesItOnlyWhenItIsCommittedInItsOwnView() {
    // given a follower and a configuration that fences its incarnation
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var called = new AtomicInteger();
    follower.addFencedListener(called::incrementAndGet);
    final var commitIndex = onRaftThread(follower, () -> follower.getContext().getCommitIndex());
    final var fenced = List.of(new FencedMember(idOf(follower), 0L));
    final var sender = protocolFactory.newServerProtocol(MemberId.from("test-leader"));

    // when the configuration is beyond its commit index, so it is not committed in its view
    final var uncommitted =
        sender.configure(
            idOf(follower),
            stamped(fencingConfiguration(leader, commitIndex + 50, fenced, false), 0L));
    assertThat(uncommitted).succeedsWithin(Duration.ofSeconds(5));

    // then it does not act on it
    Awaitility.await("the follower ignores an uncommitted fence entry")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(() -> assertThat(called).hasValue(0));
    assertThat(follower.getRole()).isNotEqualTo(Role.INACTIVE);
  }

  @Test
  void shouldDiscardAnAbandonedFenceWhenANewLeaderCommitsANoOpAtItsIndex() {
    // given only one follower receives the old leader's configure, without the log entry
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var successor = followersOf(cluster, leader).getLast();
    follower.disallowCampaigning().join();
    final var context = follower.getContext();
    final var called = new AtomicInteger();
    follower.addFencedListener(called::incrementAndGet);
    final var index = onRaftThread(leader, () -> leader.getContext().getCommitIndex()) + 1;
    Awaitility.await()
        .until(
            () ->
                onRaftThread(follower, context::getCommitIndex) == index - 1
                    && onRaftThread(successor, successor.getContext()::getCommitIndex)
                        == index - 1);
    final var original = onRaftThread(follower, () -> configurationOf(follower).index());
    final var fenced = List.of(new FencedMember(idOf(follower), 0L));
    final var request = fencingConfiguration(leader, index, fenced, false);
    assertThat(leader.getContext().getProtocol().configure(idOf(follower), request).join().status())
        .isEqualTo(Status.OK);
    assertThat(onRaftThread(follower, context::getCurrentConfigurationIndex)).isEqualTo(index);

    // when the next leader commits its own initial entry instead
    leader.shutdown().join();
    servers.remove(leader);
    Awaitility.await().until(() -> onRaftThread(follower, context::getCommitIndex) >= index);

    // then the abandoned fence neither takes effect nor becomes the recovery configuration
    assertThat(called).hasValue(0);
    assertThat(follower.getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(onRaftThread(follower, context::getCurrentConfigurationIndex)).isEqualTo(original);
    assertThat(onRaftThread(follower, () -> context.getMetaStore().loadConfiguration().index()))
        .isEqualTo(original);
  }

  @Test
  void shouldRecoverWhenALeaderConfiguresAMemberOfAHigherTerm() {
    // given a leader with one reachable follower, whose term is higher than the term of the
    // leader, while the third member is unavailable
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    final var follower = followers.getFirst();
    final var unavailable = followers.getLast();
    unavailable.shutdown().join();
    servers.remove(unavailable);
    final var higherTerm = onRaftThread(leader, leader::getTerm) + 5;
    onRaftThread(
        follower,
        () -> {
          follower.getContext().setTerm(higherTerm);
          return null;
        });

    // when the leader has a new configuration, which needs the follower for its quorum
    final var reconfigured = reconfigureAsync(leader, cluster, List.of(), 1L);

    // then the follower takes the configuration, or the leader learns the higher term and the
    // cluster elects a leader of that term
    Awaitility.await("the cluster recovers")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(
                        (reconfigured.isDone() && reconfigured.join().status() == Status.OK)
                            || onRaftThread(leader, leader::getTerm) >= higherTerm)
                    .isTrue());
  }

  @Test
  void shouldRejectAFenceThatALeaderOfAnEarlierTermSendsLate() {
    // given a fence that the leader appended but never sent, and a successor of a later term
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var successor = followersOf(cluster, leader).getLast();
    follower.disallowCampaigning().join();
    final var context = follower.getContext();
    final var index = onRaftThread(leader, () -> leader.getContext().getCommitIndex()) + 1;
    final var fenced = List.of(new FencedMember(idOf(follower), 0L));
    final var request = fencingConfiguration(leader, index, fenced, false);
    final var original = onRaftThread(follower, context::getCurrentConfigurationIndex);
    leader.shutdown().join();
    servers.remove(leader);
    Awaitility.await().until(() -> onRaftThread(follower, context::getTerm) > request.term());

    // when the configuration of the old leader arrives only now
    final var response =
        successor.getContext().getProtocol().configure(idOf(follower), request).join();

    // then the follower does not take it: once the entries of the successor are compacted, it
    // could not tell at commit that the fence was abandoned
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(onRaftThread(follower, context::getCurrentConfigurationIndex)).isEqualTo(original);
  }

  @Test
  void shouldActOnAForcedFenceWithoutALogEntry() {
    // given a follower of the system partition
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var called = new AtomicInteger();
    follower.addFencedListener(called::incrementAndGet);
    final var fence = new FencedMember(idOf(follower), 0L);

    // when a forced change fences this replica
    onRaftThread(
        follower,
        () -> {
          final var current = configurationOf(follower);
          follower
              .getContext()
              .getCluster()
              .configure(
                  new Configuration(
                      current.index() + 1,
                      follower.getTerm(),
                      System.currentTimeMillis(),
                      List.of(new DefaultRaftMember(idOf(leader), Type.ACTIVE, Instant.now())),
                      List.of(),
                      true,
                      List.of(fence),
                      1L));
          return null;
        });

    // then no log entry is needed for this fence
    assertThat(called).hasValue(1);
    assertThat(follower.getRole()).isEqualTo(Role.INACTIVE);
  }

  @Test
  void shouldNotActOnAFenceEntryThatItsLogHasButIsNotCommittedWhenItRestarts() throws Exception {
    // given a leader that cut itself off from both followers, and appended a configuration that
    // fences its own incarnation, which cannot commit
    final var cluster = startCluster(true);
    final var leader = awaitLeader(cluster);
    final var leaderId = idOf(leader);
    final var fence = new FencedMember(leaderId, 0L);
    followersOf(cluster, leader).forEach(follower -> protocolFactory.partition(idOf(follower)));
    final var members = onRaftThread(leader, () -> configurationOf(leader).newMembers());
    final var term = leader.getTerm();
    leader.shutdown().join();
    servers.remove(leader);
    final var storage = storage(leaderId);
    try (final var meta = storage.openMetaStore();
        final var log = storage.openLog(meta, null)) {
      log.append(
          new RaftLogEntry(
              term,
              new ConfigurationEntry(
                  System.currentTimeMillis(), members, List.of(), List.of(fence), 1L)));
      log.flush();
    }

    // when it restarts with its data
    final var others = cluster.stream().filter(server -> server != leader).toList();
    final var called = new AtomicInteger();
    final var restarted =
        createServer(leaderId, true, others.stream().map(RaftFencingTest::idOf).toList());
    restarted.addFencedListener(called::incrementAndGet);
    // the followers stay cut off, so the server cannot become ready, which is what a bootstrap
    // waits for: it is enough that the server has read its log and its stored configuration
    restarted.bootstrap(id1, id2, id3);
    Awaitility.await("the restarted server loaded the configuration of its log")
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                onRaftThread(
                    restarted,
                    () ->
                        restarted.getContext().getCluster().getConfiguration() != null
                            && restarted
                                .getContext()
                                .getCluster()
                                .getConfiguration()
                                .fenced()
                                .contains(fence)));

    // then it did not take the entry that is not committed for a fence
    Awaitility.await("the restarted server does not act on the fence entry")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(3))
        .untilAsserted(
            () -> {
              assertThat(called).hasValue(0);
              assertThat(restarted.getRole()).isNotEqualTo(Role.INACTIVE);
            });
  }

  @Test
  void shouldFenceTheRemovedMemberWhenASuccessorHoldsOnlyTheFinalConfigureRequest() {
    // given four voters, and a removal whose joint entry committed everywhere but whose final
    // entry only reached the replicas as a configure request, which one successor took
    final var id4 = MemberId.from("4");
    final var all = List.of(id1, id2, id3, id4);
    final var cluster =
        all.stream()
            .map(id -> createServer(id, true, all.stream().filter(o -> !o.equals(id)).toList()))
            .toList();
    CompletableFuture.allOf(
            cluster.stream()
                .map(s -> s.bootstrap(all.toArray(MemberId[]::new)))
                .toArray(CompletableFuture[]::new))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    final var leader = awaitLeader(cluster);
    final var others = followersOf(cluster, leader);
    final var removed = others.get(0);
    final var successor = others.get(1);
    final var third = others.get(2);
    removed.disallowCampaigning().join();
    third.disallowCampaigning().join();
    final var last = onRaftThread(leader, () -> leader.getContext().getLog().getLastIndex());
    final var jointIndex = last + 1;
    final var finalIndex = last + 2;
    Awaitility.await()
        .until(
            () ->
                cluster.stream()
                    .allMatch(s -> onRaftThread(s, () -> s.getContext().getCommitIndex()) == last));
    final var protocol = (TestRaftServerProtocol) leader.getContext().getTransportProtocol();
    protocol.interceptDelivery(
        VersionedAppendRequest.class,
        (receiver, request) ->
            request.entries().stream().anyMatch(e -> e.index() >= finalIndex)
                ? CompletableFuture.failedFuture(new IllegalStateException("blocked"))
                : CompletableFuture.completedFuture(null));
    protocol.interceptDelivery(
        ConfigureRequest.class,
        (receiver, request) ->
            request.index() >= finalIndex && !receiver.equals(idOf(successor))
                ? CompletableFuture.failedFuture(new IllegalStateException("blocked"))
                : CompletableFuture.completedFuture(null));
    final var fenced = onRaftThread(leader, () -> List.copyOf(configurationOf(leader).fenced()));
    final var version = onRaftThread(leader, () -> configurationOf(leader).membershipVersion());
    reconfigureAsync(leader, List.of(leader, successor, third), fenced, version + 1);
    Awaitility.await("the successor has the final configuration but not its entry")
        .atMost(Duration.ofSeconds(20))
        .until(
            () ->
                onRaftThread(successor, () -> successor.getContext().getCurrentConfigurationIndex())
                        == finalIndex
                    && onRaftThread(successor, () -> successor.getContext().getLog().getLastIndex())
                        == jointIndex);

    // when the leader is lost and the successor takes over
    leader.shutdown().join();
    servers.remove(leader);
    Awaitility.await("the successor leads")
        .atMost(Duration.ofSeconds(30))
        .until(() -> successor.getRole() == Role.LEADER);

    // then the removed member ends up on the committed fence list
    final var removedFence = new FencedMember(idOf(removed), 0L);
    Awaitility.await("the removal is committed with its fence")
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(
            () ->
                assertThat(
                        onRaftThread(
                            successor,
                            () -> successor.getContext().getCluster().getCommittedConfiguration()))
                    .satisfies(
                        committed -> {
                          assertThat(committed.index()).isGreaterThan(finalIndex);
                          assertThat(committed.oldMembers()).isEmpty();
                          assertThat(committed.fenced()).contains(removedFence);
                        }));
  }

  private ConfigureRequest fencingConfiguration(
      final RaftServer leader,
      final long index,
      final List<FencedMember> fenced,
      final boolean committed) {
    return ConfigureRequest.builder()
        .withTerm(leader.getTerm())
        .withConfigurationTerm(leader.getTerm())
        .withLeader(idOf(leader))
        .withIndex(index)
        .withTime(System.currentTimeMillis())
        .withNewMembers(
            List.of(
                new DefaultRaftMember(id1, Type.ACTIVE, Instant.now(), 0L),
                new DefaultRaftMember(id2, Type.ACTIVE, Instant.now(), 0L),
                new DefaultRaftMember(id3, Type.ACTIVE, Instant.now(), 0L)))
        .withFenced(fenced)
        .withMembershipVersion(1L)
        .withCommitted(committed)
        .build();
  }

  // ---- helpers ----

  private static InstallRequest.Builder nextChunk(
      final MemberId leader,
      final InMemorySnapshot snapshot,
      final SnapshotChunkReader reader,
      final boolean initial) {
    final var chunkId = reader.nextId();
    final var chunk = reader.next();
    return InstallRequest.builder()
        .withLeader(leader)
        .withIndex(snapshot.getIndex())
        .withTerm(snapshot.getTerm())
        .withVersion(snapshot.version())
        .withChunkId(chunkId)
        .withNextChunkId(reader.nextId())
        .withData(new SnapshotChunkImpl(chunk).toByteBuffer())
        .withInitial(initial)
        .withComplete(!reader.hasNext());
  }

  private PollRequest poll(final long term) {
    return PollRequest.builder()
        .withTerm(term)
        .withCandidate(id9)
        .withLastLogIndex(0)
        .withLastLogTerm(0)
        .build();
  }

  private VoteRequest vote(final long term) {
    return VoteRequest.builder()
        .withTerm(term)
        .withCandidate(id9)
        .withLastLogIndex(0)
        .withLastLogTerm(0)
        .build();
  }

  private VersionedAppendRequest append(final long term) {
    return VersionedAppendRequest.builder()
        .withVersion(2)
        .withTerm(term)
        .withLeader(id9)
        .withPrevLogIndex(0)
        .withPrevLogTerm(0)
        .withEntries(Collections.emptyList())
        .withCommitIndex(0)
        .build();
  }

  private ConfigureRequest configure(final long term) {
    return ConfigureRequest.builder()
        .withTerm(term)
        .withLeader(id9)
        .withIndex(1)
        .withTime(System.currentTimeMillis())
        .withNewMembers(
            List.of(new DefaultRaftMember(id9, Type.ACTIVE, Instant.now(), FENCED_INCARNATION)))
        .build();
  }

  private static <T extends AbstractRaftRequest> T stamped(
      final T request, final long incarnation) {
    request.stampIncarnation(incarnation);
    return request;
  }

  private static <T extends AbstractRaftResponse> T stampedResponse(
      final T response, final long incarnation) {
    response.stampIncarnation(incarnation);
    return response;
  }

  private static PollResponse pollResponse(final long incarnation) {
    return stampedResponse(
        PollResponse.builder().withStatus(Status.OK).withTerm(1).withAccepted(false).build(),
        incarnation);
  }

  private static RaftError.Type errorTypeOf(
      final CompletableFuture<? extends RaftResponse> future) {
    final var response = future.orTimeout(5, TimeUnit.SECONDS).join();
    return response.status() == Status.ERROR ? response.error().type() : null;
  }

  private static MemberId idOf(final RaftServer server) {
    return server.cluster().getLocalMember().memberId();
  }

  private List<RaftServer> followersOf(final List<RaftServer> cluster, final RaftServer leader) {
    return cluster.stream().filter(server -> server != leader).toList();
  }

  private List<RaftServer> startClusterWithReplacedVoters() {
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(id1, Type.ACTIVE, Instant.now(), FENCED_INCARNATION),
            new DefaultRaftMember(id2, Type.ACTIVE, Instant.now(), NEXT_INCARNATION),
            new DefaultRaftMember(id3, Type.ACTIVE, Instant.now(), EARLIER_INCARNATION));
    final var fenced =
        members.stream().map(member -> new FencedMember(member.memberId(), 0L)).toList();
    final var configuration =
        new Configuration(0, 0, System.currentTimeMillis(), members, List.of(), false, fenced, 1L);
    for (final var member : members) {
      try (final var meta = storage(member.memberId()).openMetaStore()) {
        meta.storeIncarnation(member.incarnation());
        meta.storeConfiguration(configuration);
        meta.storeTerm(1);
      }
    }
    return startCluster(true);
  }

  private List<RaftServer> startCluster(final boolean systemPartition) {
    final var s1 = createServer(id1, systemPartition, List.of(id2, id3));
    final var s2 = createServer(id2, systemPartition, List.of(id1, id3));
    final var s3 = createServer(id3, systemPartition, List.of(id1, id2));
    CompletableFuture.allOf(
            s1.bootstrap(id1, id2, id3), s2.bootstrap(id1, id2, id3), s3.bootstrap(id1, id2, id3))
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    return List.of(s1, s2, s3);
  }

  private RaftServer awaitLeader(final List<RaftServer> candidates) {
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
    final var ready = new CompletableFuture<Void>();
    onRaftThread(
        leader.get(),
        () -> {
          ((LeaderRole) leader.get().getContext().getRaftRole())
              .onInitialEntriesCommitted(() -> ready.complete(null));
          return null;
        });
    ready.orTimeout(10, TimeUnit.SECONDS).join();
    appendEntry(leader.get()).orTimeout(10, TimeUnit.SECONDS).join();
    return leader.get();
  }

  /**
   * Changes the configuration to the members, with these fence entries, and waits for the commit.
   */
  private void reconfigure(
      final RaftServer leader,
      final List<RaftServer> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    assertThat(reconfigureAsync(leader, members, fenced, membershipVersion))
        .succeedsWithin(Duration.ofSeconds(20))
        .satisfies(response -> assertThat(response.status()).isEqualTo(Status.OK));
  }

  private void reconfigureMembers(
      final RaftServer leader,
      final List<RaftMember> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    assertThat(sendReconfigure(leader, members, fenced, membershipVersion))
        .succeedsWithin(Duration.ofSeconds(20))
        .satisfies(response -> assertThat(response.status()).isEqualTo(Status.OK));
  }

  private CompletableFuture<ReconfigureResponse> reconfigureAsync(
      final RaftServer leader,
      final List<RaftServer> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    return sendReconfigure(
        leader,
        members.stream()
            .<RaftMember>map(
                server -> new DefaultRaftMember(idOf(server), Type.ACTIVE, Instant.now(), 0L))
            .toList(),
        fenced,
        membershipVersion);
  }

  private CompletableFuture<ReconfigureResponse> sendReconfigure(
      final RaftServer leader,
      final List<RaftMember> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    final var configuration = onRaftThread(leader, () -> configurationOf(leader));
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

  private static Configuration configurationOf(final RaftServer server) {
    return server.getContext().getCluster().getConfiguration();
  }

  private RaftStorage storage(final MemberId id) {
    return RaftStorage.builder(meterRegistry)
        .withDirectory(tmp.resolve(id.id()).toFile())
        .withSnapshotStore(new TestSnapshotStore(new AtomicReference<>()))
        .withMaxSegmentSize(1024 * 10)
        .build();
  }

  private RaftServer createServer(
      final MemberId id, final boolean systemPartition, final List<MemberId> others) {
    final var storage = storage(id);
    final var partitionConfig =
        new RaftPartitionConfig()
            .setElectionTimeout(Duration.ofMillis(500))
            .setHeartbeatInterval(Duration.ofMillis(HEARTBEAT_MS));
    partitionConfig.setSystemPartition(systemPartition);
    final var server =
        RaftServer.builder(id)
            .withMembershipService(
                StaticClusterMembershipService.of(id, others.toArray(MemberId[]::new)))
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

  /** A member that is not a server: it records the requests that it gets and answers them. */
  private static final class Recorder {
    private final List<ConfigureRequest> configures = new CopyOnWriteArrayList<>();
    private final List<Long> configureTimes = new CopyOnWriteArrayList<>();
    private final List<VersionedAppendRequest> appends = new CopyOnWriteArrayList<>();

    private Recorder(final TestRaftServerProtocol protocol) {
      protocol.registerConfigureHandler(
          request -> {
            configures.add(request);
            configureTimes.add(System.currentTimeMillis());
            return CompletableFuture.completedFuture(
                ConfigureResponse.builder().withStatus(Status.OK).build());
          });
      protocol.registerAppendV2Handler(
          request -> {
            appends.add(request);
            return CompletableFuture.completedFuture(
                AppendResponse.builder()
                    .withStatus(Status.ERROR)
                    .withError(RaftError.Type.ILLEGAL_MEMBER_STATE, "recorder")
                    .build());
          });
    }

    private void clear() {
      configures.clear();
      configureTimes.clear();
      appends.clear();
    }
  }
}
