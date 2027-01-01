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
import io.atomix.raft.cluster.RaftConfigurationView.Member;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.RaftContext.FencedException;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReadConfigurationRequest;
import io.atomix.raft.protocol.ReadConfigurationResponse;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The request that reads the configuration of the leader from any member: the leader answers it, a
 * follower or a passive member forwards it, a member without a leader says so, and a sender on the
 * committed fence list is rejected as it is for the other requests, which tells a member that left
 * that its removal has committed.
 */
final class RaftReadLeaderConfigurationTest {
  private static final MemberId ID1 = MemberId.from("1");
  private static final MemberId ID2 = MemberId.from("2");
  private static final MemberId ID3 = MemberId.from("3");
  private static final long FROM_OWN_CONFIGURATION = -1L;
  private static final MemberId ID4 = MemberId.from("4");
  private static final MemberId ID5 = MemberId.from("5");
  private static final MemberId ID6 = MemberId.from("6");
  private static final MemberId ID9 = MemberId.from("9");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  private final Map<MemberId, TestRaftServerProtocol> protocols = new ConcurrentHashMap<>();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @AfterEach
  void cleanup() {
    for (final var server : servers) {
      server.shutdown().join();
    }
  }

  @Test
  void shouldReadTheConfigurationOfTheLeaderFromTheLeaderItself() {
    // given a cluster with a leader
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);

    // when a member that is not part of the cluster asks the leader
    final var response = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9)).join();

    // then it gets the configuration that the leader reads
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(response.configuration()).isEqualTo(leader.configuration().join());
    assertThat(response.configuration().members())
        .extracting(Member::id, Member::type, Member::incarnation)
        .containsExactlyInAnyOrder(
            tuple(ID1, Type.ACTIVE, 0L), tuple(ID2, Type.ACTIVE, 0L), tuple(ID3, Type.ACTIVE, 0L));
  }

  @Test
  void shouldReadTheConfigurationOfTheLeaderThroughAFollower() {
    // given a leader that changed its configuration, so that the data is more than the initial one
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var fence = new FencedMember(ID9, 3L);
    final var members = List.copyOf(configurationOf(leader).newMembers());
    assertThat(sendReconfigure(leader, members, List.of(fence), 7L).join().status())
        .isEqualTo(Status.OK);
    Awaitility.await("the follower knows the committed change")
        .atMost(Duration.ofSeconds(10))
        .until(() -> follower.configuration().join().membershipVersion() == 7L);

    // when a member of the cluster, that leader excluded, asks the follower
    final var response = askerOf(ID9, 4L).readConfiguration(idOf(follower), request(ID9)).join();

    // then the follower answers with the configuration of the leader
    assertThat(response.status()).isEqualTo(Status.OK);
    final var read = response.configuration();
    assertThat(read.membershipVersion()).isEqualTo(7L);
    assertThat(read.fenced()).containsExactly(fence);
    assertThat(read.committed()).isTrue();
    assertThat(read.joint()).isFalse();
    assertThat(read.index()).isEqualTo(leader.configuration().join().index());
    assertThat(read.term()).isEqualTo(leader.configuration().join().term());
  }

  @Test
  void shouldReadTheConfigurationOfTheLeaderThroughAPassiveMember() {
    // given a cluster in which one member is passive
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var voter = votersOtherThan(cluster, leader, 1).getFirst();
    final var passive = votersOtherThan(cluster, leader, 2).getFirst();
    final var withPassive =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(voter), Type.ACTIVE, 0L),
            member(idOf(passive), Type.PASSIVE, 0L));
    assertThat(sendReconfigure(leader, withPassive, List.of(), 1L).join().status())
        .isEqualTo(Status.OK);
    Awaitility.await("the member is passive")
        .atMost(Duration.ofSeconds(10))
        .until(() -> passive.getRole() == Role.PASSIVE);

    // when a member asks through it
    final var response = askerOf(ID9, 0L).readConfiguration(idOf(passive), request(ID9)).join();

    // then the passive member answers with the configuration of the leader
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(response.configuration().members())
        .extracting(Member::id, Member::type)
        .containsExactlyInAnyOrder(
            tuple(idOf(leader), Type.ACTIVE),
            tuple(idOf(voter), Type.ACTIVE),
            tuple(idOf(passive), Type.PASSIVE));
    assertThat(response.configuration().membershipVersion()).isEqualTo(1L);
  }

  @Test
  void shouldReadAJointConfigurationAsJoint() {
    // given a leader that cannot commit a change that removes a voter, as no append that carries
    // entries arrives, while its heartbeats still do, so a quorum confirms it as the leader
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    protocols
        .get(idOf(leader))
        .interceptRequest(
            VersionedAppendRequest.class,
            append ->
                append.entries().isEmpty()
                    ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.<Void>failedFuture(
                        new IllegalStateException("entries are not delivered")));
    final var staying = idOf(followers.getFirst());
    sendReconfigure(
        leader,
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(staying, Type.ACTIVE, 0L)),
        List.of(),
        2L);
    Awaitility.await("the joint configuration was appended")
        .atMost(Duration.ofSeconds(10))
        .until(() -> leader.configuration().join().joint());

    // when a member asks the leader
    final var response = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9)).join();

    // then the joint state is there, with the old members, and it is not committed
    final var read = response.configuration();
    assertThat(read.joint()).isTrue();
    assertThat(read.committed()).isFalse();
    assertThat(read.oldMembers()).extracting(Member::id).containsExactlyInAnyOrder(ID1, ID2, ID3);
    assertThat(read.members())
        .extracting(Member::id)
        .containsExactlyInAnyOrder(idOf(leader), staying);
    assertThat(read.membershipVersion()).isEqualTo(2L);
  }

  @Test
  void shouldAnswerNoLeaderWhenTheMemberKnowsNone() {
    // given a follower that knows no leader, as nobody can reach it and it times out
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    protocolFactory.partition(idOf(follower));
    Awaitility.await("the follower has no leader")
        .atMost(Duration.ofSeconds(10))
        .until(() -> onRaftThread(follower, () -> follower.getContext().getLeader() == null));

    // when a member asks it
    final var response = askerOf(ID9, 0L).readConfiguration(idOf(follower), request(ID9)).join();

    // then it answers that there is no leader, and returns no configuration
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.NO_LEADER);
    assertThat(response.configuration()).isNull();
  }

  @Test
  void shouldRejectTheRequestOfAFencedSender() {
    // given a leader whose committed configuration fences member 9 with incarnation 5
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var members = List.copyOf(configurationOf(leader).newMembers());
    assertThat(
            sendReconfigure(leader, members, List.of(new FencedMember(ID9, 5L)), 1L)
                .join()
                .status())
        .isEqualTo(Status.OK);
    // only a committed fence entry is answered with FENCED
    Awaitility.await("the follower knows the fence entry as committed")
        .atMost(Duration.ofSeconds(10))
        .until(
            () -> {
              final var view = follower.configuration().join();
              return view.fenced().size() == 1 && view.committed();
            });

    // when member 9 of the fenced incarnation asks the leader and a follower
    final var throughLeader = askerOf(ID9, 5L).readConfiguration(idOf(leader), request(ID9)).join();
    final var throughFollower =
        askerOf(ID9, 5L).readConfiguration(idOf(follower), request(ID9)).join();

    // then both reject it as fenced and return no configuration
    assertThat(throughLeader.error().type()).isEqualTo(RaftError.Type.FENCED);
    assertThat(throughFollower.error().type()).isEqualTo(RaftError.Type.FENCED);
    assertThat(throughLeader.configuration()).isNull();
    assertThat(throughFollower.configuration()).isNull();

    // and another incarnation of the same member is answered
    final var next = askerOf(ID9, 6L).readConfiguration(idOf(follower), request(ID9)).join();
    assertThat(next.status()).isEqualTo(Status.OK);
  }

  @Test
  void shouldNotAnswerInADataPartition() {
    // given a cluster that is not the system partition
    final var cluster = startCluster(false, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);

    // when a member asks the leader
    final var response = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9)).join();

    // then it answers that it cannot, and returns no configuration
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.UNAVAILABLE);
    assertThat(response.configuration()).isNull();
  }

  @Test
  void shouldReadTheConfigurationOfTheLeaderThroughAnotherMemberOfTheServer() {
    // given a cluster with a leader
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    final var other = followersOf(cluster, leader).getLast();

    // when a server reads the leader's configuration through another member
    final var read = follower.readLeaderConfiguration(idOf(other)).join();

    // then it gets what the leader reads
    assertThat(read).isEqualTo(leader.configuration().join());
  }

  @Test
  void shouldFailTheReadWithNoLeaderWhenTheMemberKnowsNone() {
    // given a follower that knows no leader, and a server that is not in the cluster
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var follower = followersOf(cluster, leader).getFirst();
    protocolFactory.partition(idOf(follower));
    Awaitility.await("the follower has no leader")
        .atMost(Duration.ofSeconds(10))
        .until(() -> onRaftThread(follower, () -> follower.getContext().getLeader() == null));
    storeIncarnation(ID9.id(), 0L);
    final var reader = createServer(ID9, true, ID1, ID2, ID3);
    startWithoutConfiguration(reader);

    // when the server reads the configuration of the leader through the follower
    final var read = reader.readLeaderConfiguration(idOf(follower));

    // then the read fails with no leader, so that the caller retries
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RaftException.NoLeader.class);
  }

  @Test
  void shouldFenceTheServerWhoseReadIsRejectedAsFenced() {
    // given a leader whose committed configuration fences member 9 with incarnation 5
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var members = List.copyOf(configurationOf(leader).newMembers());
    assertThat(
            sendReconfigure(leader, members, List.of(new FencedMember(ID9, 5L)), 1L)
                .join()
                .status())
        .isEqualTo(Status.OK);
    storeIncarnation(ID9.id(), 5L);
    final var reader = createServer(ID9, true, ID1, ID2, ID3);
    final var called = new AtomicInteger();
    reader.addFencedListener(called::incrementAndGet);
    startWithoutConfiguration(reader);

    // when member 9 of that incarnation reads the configuration of the leader
    final var read = reader.readLeaderConfiguration(idOf(leader));

    // then the read fails as fenced, and the server knows that it is fenced
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(FencedException.class);
    Awaitility.await("the server is fenced")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              assertThat(onRaftThread(reader, () -> reader.getContext().isFenced())).isTrue();
              assertThat(called).hasValue(1);
            });
  }

  @Test
  void shouldNotConfirmLeadershipWithRejectedHeartbeats() {
    // given neither voter accepts the leader's appends, but both reply
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    protocols
        .get(idOf(leader))
        .interceptResponse(
            AppendResponse.class,
            ignored ->
                CompletableFuture.completedFuture(
                    AppendResponse.builder()
                        .withStatus(Status.ERROR)
                        .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                        .build()));

    // when the leader is asked for an authoritative read
    final var answer = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9)).join();

    // then contact alone is insufficient
    assertThat(answer.status()).isEqualTo(Status.ERROR);
    assertThat(answer.error().type()).isEqualTo(RaftError.Type.NO_LEADER);
  }

  @Test
  void shouldNotResendHeartbeatsOnEveryReplyWhileNoQuorumConfirmsTheLeader() {
    // given five voters: one that the leader cannot reach, two that reject its appends but reply,
    // and one that accepts them, so that no quorum confirms the leader, but enough members reply
    // to keep it from stepping down
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4, ID5);
    final var leader = awaitLeader(cluster);
    final var followers = followersOf(cluster, leader);
    followers.forEach(follower -> follower.disallowCampaigning().join());
    protocols.get(idOf(leader)).disconnect(idOf(followers.get(0)));
    final var rejectingFollowers = followers.subList(1, 3);
    for (final var rejecting : rejectingFollowers) {
      protocols
          .get(idOf(rejecting))
          .registerAppendV2Handler(
              request ->
                  CompletableFuture.completedFuture(
                      AppendResponse.builder()
                          .withTerm(request.term())
                          .withStatus(Status.ERROR)
                          .withError(RaftError.Type.ILLEGAL_MEMBER_STATE)
                          .build()));
    }
    final Map<MemberId, AtomicInteger> sent = new ConcurrentHashMap<>();
    protocols
        .get(idOf(leader))
        .interceptRequest(
            VersionedAppendRequest.class,
            (BiConsumer<MemberId, VersionedAppendRequest>)
                (to, request) ->
                    sent.computeIfAbsent(to, id -> new AtomicInteger()).incrementAndGet());

    // when the leader keeps sending heartbeats for two seconds, twenty heartbeat intervals
    // then it sends each rejecting member about one request per heartbeat interval, not one per
    // reply
    Awaitility.await("the leader sends a bounded number of appends to the rejecting members")
        .during(Duration.ofSeconds(2))
        .atMost(Duration.ofSeconds(5))
        .until(
            () ->
                rejectingFollowers.stream()
                    .allMatch(
                        rejecting ->
                            sent.getOrDefault(idOf(rejecting), new AtomicInteger()).get() < 200));
    assertThat(leader.isLeader()).isTrue();
  }

  @Test
  void shouldReadWithOnlyOneVoterAndAnUnreachablePassiveReplica() {
    // given the leader is the entire voting quorum
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var passive = idOf(followersOf(cluster, leader).getFirst());
    final var target =
        List.of(member(idOf(leader), Type.ACTIVE, 0), member(passive, Type.PASSIVE, 0));
    assertThat(sendReconfigure(leader, target, List.of(), 2).join().status()).isEqualTo(Status.OK);
    protocolFactory.partition(passive);

    // when no remote member can confirm leadership
    final var answer = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9)).join();

    // then a passive replica cannot prevent a read
    assertThat(answer.status()).isEqualTo(Status.OK);
    assertThat(answer.configuration()).isEqualTo(leader.configuration().join());
  }

  @Test
  void shouldNotConfirmLeadershipWithoutATargetToReplicateTo() {
    // given a sole leader, of incarnation 0, in a joint configuration whose new voter is another
    // incarnation of itself, which it never reaches, and no other member to replicate to
    final var cluster = startCluster(true, ID1);
    final var leader = awaitLeader(cluster);
    onRaftThread(
        leader,
        () -> {
          final var raftCluster = leader.getContext().getCluster();
          final var current = raftCluster.getConfiguration();
          raftCluster.configure(
              new io.atomix.raft.storage.system.Configuration(
                  leader.getContext().getLog().getLastIndex() + 1,
                  current.term(),
                  Instant.now().toEpochMilli(),
                  List.of(member(ID1, Type.ACTIVE, 1L)),
                  current.newMembers()));
          return null;
        });

    // when the leader is asked for its configuration
    final var answer = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9)).join();

    // then it does not answer without a quorum to confirm it
    assertThat(answer.status()).describedAs("the answer %s", answer).isEqualTo(Status.ERROR);
    assertThat(answer.error().type()).isEqualTo(RaftError.Type.NO_LEADER);
  }

  @Test
  void shouldFailLeaderReadsOutsideTheServerLifetime() {
    // given a fresh replica with no incarnation yet
    final var reader = createServer(ID9, true, ID1);

    // when a read is attempted before startup or after shutdown
    final var before = reader.readLeaderConfiguration(ID1);
    startWithoutConfiguration(reader);
    reader.shutdown().join();
    final var after = reader.readLeaderConfiguration(ID1);

    // then neither read goes to the wire or waits for a stopped executor
    for (final var result : List.of(before, after)) {
      assertThat(result)
          .failsWithin(Duration.ofSeconds(2))
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void shouldFailAnOutstandingReadWhenTheReaderShutsDown() throws Exception {
    // given a relay that has received the request but has not responded
    final var reader = createServer(ID9, true, ID1);
    startWithoutConfiguration(reader);
    final var received = new CompletableFuture<Void>();
    final var reply = new CompletableFuture<ReadConfigurationResponse>();
    protocolFactory
        .newServerProtocol(ID1)
        .registerReadConfigurationHandler(
            request -> {
              received.complete(null);
              return reply;
            });
    final var read = reader.readLeaderConfiguration(ID1);
    received.get(5, TimeUnit.SECONDS);

    // when shutdown closes the reader's executor
    reader.shutdown().join();
    reply.complete(
        ReadConfigurationResponse.builder()
            .withStatus(Status.ERROR)
            .withError(RaftError.Type.NO_LEADER)
            .build());

    // then the caller is not left waiting for a callback that cannot run
    assertThat(read).isCompletedExceptionally();
  }

  @Test
  void shouldNotAnswerWithTheStaleConfigurationOfADeposedLeader() {
    // given a leader that is cut off from the other voters, which elect a new leader that commits
    // a change of the configuration
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var oldLeader = awaitLeader(cluster);
    protocolFactory.partition(idOf(oldLeader));
    final var newLeader = awaitLeader(followersOf(cluster, oldLeader));
    final var members = List.copyOf(configurationOf(newLeader).newMembers());
    assertThat(sendReconfigure(newLeader, members, List.of(), 5L).join().status())
        .isEqualTo(Status.OK);
    assertThat(oldLeader.isLeader()).isTrue();

    // when a member that can still reach the old leader asks it
    final var response = askerOf(ID9, 0L).readConfiguration(idOf(oldLeader), request(ID9)).join();

    // then it does not answer with its stale configuration as the committed one of the leader
    assertThat(response.status())
        .describedAs(
            "a deposed leader answered %s, while the leader committed membership version 5",
            response.configuration())
        .isEqualTo(Status.ERROR);
  }

  @Test
  void shouldNotRelayTheAnswerOfALeaderThatAForcedConfigurationLeftOut() {
    // given five voters, two of which force a configuration of themselves, while the leader still
    // reaches the other two and so a quorum of the members it had
    final var voters = startFiveVotersWithTwoSurvivors();
    final var caller = voters.caller();
    final var kept = voters.kept();
    caller
        .forceConfigure(voters.survivors(), List.of(), 3L, FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();

    // when one of them reads the configuration of the leader through the other
    final var read = kept.readLeaderConfiguration(idOf(caller));

    // then it does not get the configuration of that leader: a member only forwards to a leader
    // that is in its configuration
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RaftException.NoLeader.class);
  }

  @Test
  void shouldNotRelayTheAnswerOfALeaderThatAForcedConfigurationRetainedAsPassive() {
    // given five voters, two of which force a configuration that keeps the leader only as a passive
    // member, and the leader misses the request while it still reaches the other two and so a
    // quorum of its old members
    final var voters = startFiveVotersWithTwoSurvivors();
    final var leader = voters.leader();
    final var caller = voters.caller();
    final var kept = voters.kept();
    final var members =
        List.of(
            member(idOf(caller), Type.ACTIVE, 0L),
            member(idOf(kept), Type.ACTIVE, 0L),
            member(idOf(leader), Type.PASSIVE, 0L));
    // the leader misses the force request
    protocols.get(idOf(caller)).disconnect(idOf(leader));
    caller
        .forceConfigure(members, List.of(), 3L, FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    protocols.get(idOf(caller)).reconnect(idOf(leader));
    assertThat(leader.isLeader()).isTrue();

    // when one of them reads the configuration of the leader through the other
    final var read = kept.readLeaderConfiguration(idOf(caller));

    // then it does not get the stale configuration of a leader that is no voter of the forced one
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RaftException.NoLeader.class);
  }

  @Test
  void shouldFailAReadThroughAFencedRelayAsNoLeaderWithoutFencingTheReader() {
    // given a leader whose committed configuration fences member 9 with incarnation 5, and a
    // running server of that identity that the reader uses as relay
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var reader = followersOf(cluster, leader).get(0);
    final var relayIncarnation = 5L;
    storeIncarnation(ID9.id(), relayIncarnation);
    final var relay = createServer(ID9, true, ID1, ID2, ID3);
    startWithoutConfiguration(relay);
    final var members = List.copyOf(configurationOf(leader).newMembers());
    assertThat(
            sendReconfigure(
                    leader, members, List.of(new FencedMember(idOf(relay), relayIncarnation)), 1L)
                .join()
                .status())
        .isEqualTo(Status.OK);
    final var called = new AtomicInteger();
    reader.addFencedListener(called::incrementAndGet);
    Awaitility.await("the reader knows the fence")
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                onRaftThread(
                    reader,
                    () ->
                        reader.getContext().getCluster().isFenced(idOf(relay), relayIncarnation)));

    // when it reads through the relay that is on its fence list
    final var read = reader.readLeaderConfiguration(idOf(relay));

    // then the failure is retriable, not the one that says that the reader is fenced
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RaftException.NoLeader.class);
    assertThat(called).hasValue(0);
  }

  @Test
  void shouldNotAnswerAReadWhoseConfigurationChangedBeforeAQuorumConfirmedIt() {
    // given a leader that waits for the answers of its followers to confirm a read
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var release = new CompletableFuture<Void>();
    protocols
        .get(idOf(leader))
        .interceptResponse(AppendResponse.class, response -> release.thenApply(ok -> response));
    final var before = configurationOf(leader);
    final var answer = askerOf(ID9, 0L).readConfiguration(idOf(leader), request(ID9));
    onRaftThread(leader, () -> null);

    // when the leader appends another configuration before the answers arrive
    final var change = sendReconfigure(leader, List.copyOf(before.newMembers()), List.of(), 5L);
    Awaitility.await("the leader has the new configuration")
        .atMost(Duration.ofSeconds(10))
        .until(() -> configurationOf(leader).index() > before.index());
    release.complete(null);

    // then the read is not answered: the quorum confirmed the leader of another configuration
    final var response = answer.orTimeout(10, TimeUnit.SECONDS).join();
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.NO_LEADER);
    assertThat(change.orTimeout(30, TimeUnit.SECONDS).join().status()).isEqualTo(Status.OK);
  }

  @Test
  void shouldReadThroughAMemberThatWasReplacedWhileTheReaderLagged() {
    // given a member that gets no entries from the leader, so its configuration does not change
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4, ID5);
    final var leader = awaitLeader(cluster);
    final var reader = votersOtherThan(cluster, leader, 1).getFirst();
    final var replaced = votersOtherThan(cluster, leader, 2).getFirst();
    protocolFactory.blockMessagesTo(idOf(reader));

    // and a member that is then replaced with a new incarnation, which takes part as passive
    final var members =
        cluster.stream()
            .map(
                server ->
                    server == replaced
                        ? member(idOf(server), Type.PASSIVE, 1L)
                        : member(idOf(server), Type.ACTIVE, 0L))
            .toList();
    assertThat(sendReconfigure(leader, members, List.of(), 1L).join().status())
        .isEqualTo(Status.OK);
    replaced.shutdown().join();
    storeIncarnation("replacement", 1L);
    final var replacement =
        createServerIn(
            idOf(replaced),
            "replacement",
            true,
            cluster.stream()
                .filter(server -> server != replaced)
                .map(RaftReadLeaderConfigurationTest::idOf)
                .toArray(MemberId[]::new));
    startWithoutConfiguration(replacement);
    Awaitility.await("the new incarnation is passive and knows the leader")
        .atMost(Duration.ofSeconds(20))
        .until(
            () ->
                replacement.getRole() == Role.PASSIVE
                    && onRaftThread(
                        replacement, () -> replacement.getContext().getLeader() != null));

    // when the lagging member reads the configuration of the leader through the new incarnation
    final var read = reader.readLeaderConfiguration(idOf(replaced));

    // then it gets the configuration of the leader, which any member may relay
    assertThat(read)
        .succeedsWithin(Duration.ofSeconds(10))
        .extracting(view -> view.membershipVersion())
        .isEqualTo(1L);
  }

  @Test
  void shouldFailTheReadWithNoLeaderWhenAnUnexpectedIncarnationKnowsNoLeader() {
    // given a relay that answers as another incarnation than the one the reader expects, as a
    // replacement that the reader does not know yet, and that knows no leader
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var reader = followersOf(cluster, leader).get(0);
    final var relay = idOf(followersOf(cluster, leader).get(1));
    final long replacement =
        onRaftThread(
                reader,
                () -> reader.getContext().getCluster().getExpectedIncarnation(relay).getAsLong())
            + 1;
    protocolFactory
        .newServerProtocol(relay)
        .registerReadConfigurationHandler(
            request -> {
              final var response =
                  ReadConfigurationResponse.builder()
                      .withStatus(Status.ERROR)
                      .withError(RaftError.Type.NO_LEADER)
                      .build();
              response.stampIncarnation(replacement);
              return CompletableFuture.completedFuture(response);
            });

    // when the reader reads the configuration of the leader through it
    final var read = reader.readLeaderConfiguration(relay);

    // then the read fails with no leader, so that the caller retries
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RaftException.NoLeader.class);
  }

  @Test
  void shouldNotRejectAnExternalReaderDuringAForcedConfiguration() {
    // given five voters, two of which force a configuration of themselves that fences member 9
    // with incarnation 5
    final var voters = startFiveVotersWithTwoSurvivors();
    final var caller = voters.caller();
    final var kept = voters.kept();
    caller
        .forceConfigure(
            voters.survivors(), List.of(new FencedMember(ID9, 5L)), 3L, FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();

    // when a member that is not in the forced configuration asks one of them, as an incarnation
    // that is not fenced and as the fenced one
    final var unfenced = askerOf(ID9, 6L).readConfiguration(idOf(kept), request(ID9)).join();
    final var fenced = askerOf(ID9, 5L).readConfiguration(idOf(kept), request(ID9)).join();

    // then the read of the unfenced one reaches the member, which knows no leader that it can ask,
    // and the fenced one is still rejected
    assertThat(unfenced.error().type())
        .describedAs("the answer %s", unfenced)
        .isEqualTo(RaftError.Type.NO_LEADER);
    assertThat(fenced.error().type())
        .describedAs("the answer %s", fenced)
        .isEqualTo(RaftError.Type.FENCED);
  }

  @Test
  void shouldNotReturnAViewOlderThanTheForcedConfigurationOfTheReader() {
    // given five voters, two of which force a configuration of themselves, while the leader still
    // reaches the other two and so a quorum of the members it had
    final var voters = startFiveVotersWithTwoSurvivors();
    final var leader = voters.leader();
    final var caller = voters.caller();
    final var kept = voters.kept();
    final var oldFollower = followersOf(voters.cluster(), leader).get(2);
    caller
        .forceConfigure(voters.survivors(), List.of(), 3L, FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    assertThat(leader.isLeader()).isTrue();

    // when one of them reads the configuration of the old leader directly, and through a member
    // that still follows it
    final var direct = kept.readLeaderConfiguration(idOf(leader));
    final var relayed = kept.readLeaderConfiguration(idOf(oldFollower));

    // then neither returns the view of the old leader, which is older than the one the reader
    // committed, and the caller retries
    for (final var read : List.of(direct, relayed)) {
      assertThat(read)
          .failsWithin(Duration.ofSeconds(10))
          .withThrowableOfType(ExecutionException.class)
          .withCauseInstanceOf(RaftException.NoLeader.class);
    }
  }

  @Test
  void shouldTellAMemberThatLeftThatItIsFenced() {
    // given a member that left the cluster, so that the committed configuration fences it
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var leaving = followersOf(cluster, leader).get(0);
    leaving.leave().orTimeout(30, TimeUnit.SECONDS).join();

    // when it reads the configuration of the leader
    final var read = leaving.readLeaderConfiguration(idOf(leader));

    // then the read fails as fenced, and names the member that left as the fenced one
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(FencedException.class)
        .withMessageContaining("%s with incarnation 0".formatted(idOf(leaving)));
  }

  @Test
  void shouldNotReturnAViewWithoutTheCommittedFencesOfTheReader() {
    // given five voters and a passive member, with membership version 1
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4, ID5, ID6);
    final var leader = awaitLeader(cluster);
    final var others = followersOf(cluster, leader);
    final var caller = others.get(2);
    final var reader = others.get(3);
    final var passive = others.get(4);
    for (final var server : List.of(caller, reader, passive)) {
      server.disallowCampaigning().join();
    }
    final var members =
        cluster.stream()
            .map(server -> member(idOf(server), server == passive ? Type.PASSIVE : Type.ACTIVE, 0L))
            .toList();
    assertThat(sendReconfigure(leader, members, List.of(), 1L).join().status())
        .isEqualTo(Status.OK);
    Awaitility.await("the passive member and the survivors know the committed change")
        .atMost(Duration.ofSeconds(20))
        .until(
            () ->
                passive.getRole() == Role.PASSIVE
                    && List.of(caller, reader, passive).stream()
                        .map(server -> server.configuration().join())
                        .allMatch(view -> view.committed() && view.membershipVersion() == 1L));

    // and two voters that cannot reach the leader force a configuration with the same membership
    // version, which fences the leader and the two voters that it still reaches, while the passive
    // member misses the request and still follows the leader
    for (final var survivor : List.of(caller, reader)) {
      protocols.get(idOf(leader)).disconnect(idOf(survivor));
      protocols.get(idOf(survivor)).disconnect(idOf(leader));
    }
    protocols.get(idOf(caller)).disconnect(idOf(passive));
    final var fences =
        List.of(
            new FencedMember(idOf(leader), 0L),
            new FencedMember(idOf(others.get(0)), 0L),
            new FencedMember(idOf(others.get(1)), 0L));
    caller
        .forceConfigure(
            List.of(
                member(idOf(caller), Type.ACTIVE, 0L),
                member(idOf(reader), Type.ACTIVE, 0L),
                member(idOf(passive), Type.PASSIVE, 0L)),
            fences,
            1L,
            FROM_OWN_CONFIGURATION)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
    assertThat(leader.isLeader()).isTrue();
    assertThat(reader.configuration().join().fenced()).containsAll(fences);

    // when the other survivor reads the configuration of the leader through the passive member
    final var read = reader.readLeaderConfiguration(idOf(passive));

    // then it does not get the view of the fenced leader, which drops the fences it committed
    assertThat(read)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(RaftException.NoLeader.class);
  }

  /**
   * Starts five voters, of which two followers, the caller and the one kept, cannot campaign, so
   * that they can force a configuration while the leader still reaches a quorum of the others.
   */
  private FiveVoters startFiveVotersWithTwoSurvivors() {
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4, ID5);
    final var leader = awaitLeader(cluster);
    final var caller = followersOf(cluster, leader).get(0);
    final var kept = followersOf(cluster, leader).get(1);
    caller.disallowCampaigning().join();
    kept.disallowCampaigning().join();
    return new FiveVoters(cluster, leader, caller, kept);
  }

  private static ReadConfigurationRequest request(final MemberId from) {
    return ReadConfigurationRequest.builder().withFrom(from).build();
  }

  /** A protocol endpoint of a member that is not in the cluster, as a stand-in for a sender. */
  private ReadConfigurationAsker askerOf(final MemberId id, final long incarnation) {
    final var protocol = protocolFactory.newServerProtocol(id);
    return (to, request) -> {
      request.stampIncarnation(incarnation);
      return protocol.readConfiguration(to, request);
    };
  }

  private static io.atomix.raft.storage.system.Configuration configurationOf(
      final RaftServer server) {
    return onRaftThread(server, () -> server.getContext().getCluster().getConfiguration());
  }

  private static List<RaftServer> votersOtherThan(
      final List<RaftServer> cluster, final RaftServer leader, final int nth) {
    final var others =
        cluster.stream()
            .filter(server -> server != leader)
            .sorted(java.util.Comparator.comparing(server -> idOf(server).id()))
            .toList();
    return List.of(others.get(nth - 1));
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
    return createServerIn(id, id.id(), systemPartition, others);
  }

  private RaftServer createServerIn(
      final MemberId id,
      final String directory,
      final boolean systemPartition,
      final MemberId... others) {
    final var storage =
        RaftStorage.builder(meterRegistry)
            .withDirectory(tmp.resolve(directory).toFile())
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
    final var protocol = protocolFactory.newServerProtocol(id);
    protocols.put(id, protocol);
    final var server =
        RaftServer.builder(id)
            .withMembershipService(StaticClusterMembershipService.of(id, others))
            .withProtocol(protocol)
            .withStorage(storage)
            .withPartitionConfig(partitionConfig)
            .withMeterRegistry(meterRegistry)
            .build();
    servers.add(server);
    return server;
  }

  /**
   * Gives the directory the incarnation that a server without data would generate, so that a test
   * knows it. Must be called before the server of the directory is created.
   */
  private void storeIncarnation(final String directory, final long incarnation) {
    final var storage =
        RaftStorage.builder(meterRegistry).withDirectory(tmp.resolve(directory).toFile()).build();
    try (final var meta = storage.openMetaStore()) {
      meta.storeIncarnation(incarnation);
    }
  }

  private static void startWithoutConfiguration(final RaftServer server) {
    server.startWithoutConfiguration().orTimeout(30, TimeUnit.SECONDS).join();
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

  private record FiveVoters(
      List<RaftServer> cluster, RaftServer leader, RaftServer caller, RaftServer kept) {

    /** The configuration of only the caller and the one kept, which they force. */
    List<RaftMember> survivors() {
      return List.of(member(idOf(caller), Type.ACTIVE, 0L), member(idOf(kept), Type.ACTIVE, 0L));
    }
  }

  private interface ReadConfigurationAsker {
    CompletableFuture<ReadConfigurationResponse> readConfiguration(
        MemberId to, ReadConfigurationRequest request);
  }
}
