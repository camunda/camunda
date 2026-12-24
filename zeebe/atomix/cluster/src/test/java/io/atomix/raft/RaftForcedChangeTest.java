/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.ForceConfigureResponse;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.system.Configuration;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The forced change of the system partition: it completes when the voters of the new configuration
 * answer, a passive member can make it, the fence entries are added to the own ones, and a retry
 * with the same target is accepted. The data partitions still wait for every member.
 */
final class RaftForcedChangeTest {
  private static final MemberId ID1 = MemberId.from("1");
  private static final MemberId ID2 = MemberId.from("2");
  private static final MemberId ID3 = MemberId.from("3");
  private static final MemberId ID4 = MemberId.from("4");
  // the target of a forced change is built from the own configuration of the caller
  private static final long FROM_OWN_CONFIGURATION = -1L;

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  private final Map<MemberId, TestRaftServerProtocol> protocols = new HashMap<>();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @AfterEach
  void cleanup() {
    for (final var server : servers) {
      server.shutdown().join();
    }
  }

  @Test
  void shouldCompleteTheForcedChangeWhileAPassiveMemberIsDown() {
    // given three voters and a passive member, which is down
    final var cluster = startClusterWithPassive(true);
    final var passive = cluster.passive;
    stop(passive);
    final var members = membersOf(cluster, Type.ACTIVE);

    // when a voter forces the same members with a fence entry
    final var caller = cluster.voters.getFirst();
    final var fence = new FencedMember(MemberId.from("9"), 0L);
    // no election, which would leave the forced configuration before it is asserted
    cluster.voters.forEach(voter -> voter.disallowCampaigning().join());
    final var done = caller.forceConfigure(members, List.of(fence), 5L, FROM_OWN_CONFIGURATION);

    // then it completes, and every voter that is up has the forced configuration
    assertThat(done).succeedsWithin(Duration.ofSeconds(30));
    cluster.voters.forEach(
        voter -> {
          final var configuration = configurationOf(voter);
          assertThat(configuration.force()).isTrue();
          assertThat(configuration.fenced()).contains(fence);
          assertThat(configuration.membershipVersion()).isEqualTo(5L);
        });
  }

  @Test
  void shouldCompleteTheForcedChangeWhenTheRemovedVoterAndAPassiveMemberAreDown() {
    // given three voters and a passive member, of which a voter and the passive member are down
    final var cluster = startClusterWithPassive(true);
    final var removed = cluster.voters.getLast();
    stop(removed);
    stop(cluster.passive);

    // when a voter forces a configuration with the two voters that are up and the passive member
    final var kept = cluster.voters.subList(0, 2);
    final var members =
        List.of(
            member(idOf(kept.get(0)), Type.ACTIVE, 0L),
            member(idOf(kept.get(1)), Type.ACTIVE, 0L),
            member(idOf(cluster.passive), Type.PASSIVE, 0L));
    final var done =
        kept.get(0)
            .forceConfigure(
                members, List.of(new FencedMember(idOf(removed), 0L)), 3L, FROM_OWN_CONFIGURATION);

    // then it completes and a leader of the two voters is elected
    assertThat(done).succeedsWithin(Duration.ofSeconds(30));
    final var leader = awaitLeader(kept);
    assertThat(configurationOf(leader).fenced())
        .containsExactly(new FencedMember(idOf(removed), 0L));
  }

  @Test
  void shouldCompleteTheForcedChangeOfASingleVoterWhoseOnlyOtherMemberIsDown() {
    // given three voters and a passive member, of which the passive member and two voters are down
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.voters.getFirst();
    stop(cluster.voters.get(1));
    stop(cluster.voters.get(2));
    stop(cluster.passive);

    // when the remaining voter forces a configuration of itself and the passive member
    final var members =
        List.of(
            member(idOf(caller), Type.ACTIVE, 0L), member(idOf(cluster.passive), Type.PASSIVE, 0L));
    // no election, which would leave the forced configuration before it is asserted
    caller.disallowCampaigning().join();
    final var done = caller.forceConfigure(members, List.of(), 3L, FROM_OWN_CONFIGURATION);

    // then there is no voter to wait for, and it completes
    assertThat(done).succeedsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(caller).force()).isTrue();
  }

  @Test
  void shouldCompleteAForcedChangeThatAPassiveMemberMakes() {
    // given three voters, a passive member, and a voter that is down
    final var cluster = startClusterWithPassive(true);
    final var removed = cluster.voters.getLast();
    stop(removed);
    final var kept = cluster.voters.subList(0, 2);

    // when the passive member forces a configuration without the voter that is down
    final var members =
        List.of(
            member(idOf(kept.get(0)), Type.ACTIVE, 0L),
            member(idOf(kept.get(1)), Type.ACTIVE, 0L),
            member(idOf(cluster.passive), Type.PASSIVE, 0L));
    final var done =
        cluster.passive.forceConfigure(
            members, List.of(new FencedMember(idOf(removed), 0L)), 3L, FROM_OWN_CONFIGURATION);

    // then the voters have it, and they elect a leader
    assertThat(done).succeedsWithin(Duration.ofSeconds(30));
    // the leader that they elect leaves the forced configuration, its members and fences stay
    kept.forEach(
        voter -> {
          assertThat(configurationOf(voter).membershipVersion()).isEqualTo(3L);
          assertThat(configurationOf(voter).fenced())
              .containsExactly(new FencedMember(idOf(removed), 0L));
        });
    awaitLeader(kept);
  }

  @Test
  void shouldForceAsTheReplacementOfAFencedPassiveMember() {
    // given the passive caller is a new incarnation and the voters have fenced its predecessor
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.passive;
    onRaftThread(
        caller,
        () -> {
          caller.getContext().getCluster().setLocalIncarnation(7L);
          return null;
        });
    final var target = new ArrayList<>(membersOf(cluster, Type.ACTIVE));
    target.set(target.size() - 1, member(idOf(caller), Type.PASSIVE, 7L));
    final var response = reconfigure(cluster.voters.getFirst(), target, List.of(), 2L);
    final var previous = new FencedMember(idOf(caller), 0L);
    assertThat(response.fenced()).contains(previous);
    Awaitility.await()
        .until(
            () ->
                cluster.voters.stream()
                    .allMatch(voter -> configurationOf(voter).fenced().contains(previous)));

    // when this incarnation sends the forced change
    final var forced = caller.forceConfigure(target, List.of(previous), 3L, FROM_OWN_CONFIGURATION);

    // then every voter accepts the caller and the old incarnation remains fenced
    assertThat(forced).succeedsWithin(Duration.ofSeconds(10));
    assertThat(caller.getContext().isFenced()).isFalse();
    cluster.voters.forEach(voter -> assertThat(configurationOf(voter).fenced()).contains(previous));
  }

  @Test
  void shouldRejectAnInvalidTargetBeforeTheLeaderStepsDown() {
    // given a leader, which each target names as its only member
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var before = configurationOf(leader);
    final var id = idOf(leader);

    // when the target has no voter, a different incarnation, or a fenced voter
    final var noVoter =
        leader.forceConfigure(
            List.of(member(id, Type.PASSIVE, 0)), List.of(), 1, FROM_OWN_CONFIGURATION);
    final var wrongLife =
        leader.forceConfigure(
            List.of(member(id, Type.ACTIVE, 7)), List.of(), 1, FROM_OWN_CONFIGURATION);
    final var fenced =
        leader.forceConfigure(
            List.of(member(id, Type.ACTIVE, 0)),
            List.of(new FencedMember(id, 0)),
            1,
            FROM_OWN_CONFIGURATION);

    // then none is installed or acknowledged
    for (final var result : List.of(noVoter, wrongLife, fenced)) {
      assertThat(result)
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalStateException.class);
    }
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    assertThat(configurationOf(leader)).isSameAs(before);
  }

  @Test
  void shouldNotLetAServerWithoutDataBeForcedToBeAVoter() {
    // given a server that started without data and was not admitted yet
    final var server = createServer(ID1, true, ID2, ID3);
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    final long incarnation = onRaftThread(server, () -> server.getContext().getLocalIncarnation());

    // when another member forces it to be a voter
    final var response =
        protocolFactory
            .newServerProtocol(ID2)
            .forceConfigure(
                ID1,
                ForceConfigureRequest.builder()
                    .from(ID2)
                    .withTerm(5)
                    .withIndex(3)
                    .withTime(Instant.now().toEpochMilli())
                    .withMembershipVersion(1)
                    .withNewMembers(
                        new HashSet<>(
                            List.of(
                                member(ID1, Type.ACTIVE, incarnation),
                                member(ID2, Type.ACTIVE, 0))))
                    .build())
            .orTimeout(10, TimeUnit.SECONDS)
            .join();

    // then it is rejected, and the server stays inactive without a configuration
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(response.error().message()).contains("more than passive");
    assertThat(server.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(configurationOf(server)).isNull();
  }

  @Test
  void shouldRefuseToForceBeforeTheMemberHasATerm() {
    // given a server that started without data, which has no term
    final var server = createServer(ID1, true, ID2, ID3);
    server.startWithoutConfiguration().orTimeout(10, TimeUnit.SECONDS).join();
    final long incarnation = onRaftThread(server, () -> server.getContext().getLocalIncarnation());
    assertThat(server.getTerm()).isZero();

    // when it forces itself as a passive member, with each overload
    final var byMap = server.forceConfigure(Map.of(ID1, Type.PASSIVE, ID2, Type.ACTIVE));
    final var byMembers =
        server.forceConfigure(
            List.of(member(ID1, Type.PASSIVE, incarnation), member(ID2, Type.ACTIVE, 0)),
            List.of(),
            1L,
            FROM_OWN_CONFIGURATION);

    // then both fail before anything is stored
    for (final var result : List.of(byMap, byMembers)) {
      assertThat(result)
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalStateException.class)
          .withMessageContaining("before the member has a term");
    }
    assertThat(server.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(configurationOf(server)).isNull();
    assertThat(onRaftThread(server, () -> server.getContext().getMetaStore().loadConfiguration()))
        .isNull();
  }

  @Test
  void shouldRejectATargetThatTheUncommittedConfigurationOfAPassiveCallerFences() {
    // given a passive caller that appended a configuration, not yet committed, that fences it
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.passive;
    final var members = membersOf(cluster, Type.ACTIVE);
    final var self = new FencedMember(idOf(caller), 0L);
    final var pending =
        onRaftThread(
            caller,
            () -> {
              final var current = caller.getContext().getCluster().getConfiguration();
              final var fencing =
                  new Configuration(
                      current.index() + 1000,
                      current.term(),
                      Instant.now().toEpochMilli(),
                      members,
                      List.of(),
                      false,
                      List.of(self),
                      current.membershipVersion());
              caller.getContext().getCluster().configure(fencing);
              return fencing;
            });
    assertThat(onRaftThread(caller, () -> caller.getContext().isFenced())).isFalse();

    // when it forces the same members without a fence entry
    final var forced =
        caller.forceConfigure(
            members, List.of(), pending.membershipVersion(), FROM_OWN_CONFIGURATION);

    // then it is rejected, and the fence is not made part of a forced configuration
    assertThat(forced)
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class)
        .withMessageContaining("or fences it");
    assertThat(configurationOf(caller)).isSameAs(pending);
    assertThat(onRaftThread(caller, () -> caller.getContext().isFenced())).isFalse();
  }

  @Test
  void shouldRejectHeartbeatsAndVotesFromOutsideTheForcedVoterIncarnations() {
    // given a leader that missed the force and is now passive in the survivors' view
    final var all = startCluster(true, ID1, ID2, ID3);
    final var oldLeader = awaitLeader(all);
    final var voters = all.stream().filter(server -> server != oldLeader).toList();
    final var caller = voters.getFirst();
    final var other = voters.getLast();
    voters.forEach(voter -> voter.disallowCampaigning().join());
    protocols.get(idOf(caller)).disconnect(idOf(oldLeader));
    final var members =
        List.of(
            member(idOf(oldLeader), Type.PASSIVE, 0),
            member(idOf(caller), Type.ACTIVE, 0),
            member(idOf(other), Type.ACTIVE, 0));
    assertThat(caller.forceConfigure(members, List.of(), 2, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(5));
    final var term = caller.getTerm();

    // when the missing leader sends a heartbeat and a different incarnation campaigns
    final var heartbeat =
        VersionedAppendRequest.builder()
            .withVersion(2)
            .withTerm(term + 10)
            .withLeader(idOf(oldLeader))
            .withPrevLogIndex(0)
            .withPrevLogTerm(0)
            .withEntries(List.of())
            .withCommitIndex(0)
            .build();
    final var candidate =
        VoteRequest.builder()
            .withCandidate(idOf(other))
            .withTerm(term + 11)
            .withLastLogIndex(100)
            .withLastLogTerm(term + 10)
            .build();
    candidate.stampIncarnation(7L);
    final var append = protocols.get(idOf(oldLeader)).append(idOf(caller), heartbeat).join();
    final var vote = protocols.get(idOf(other)).vote(idOf(caller), candidate).join();

    // then neither may change the term or keep the survivors following the old leader
    assertThat(append.error().type()).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(vote.error().type()).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(caller.getTerm()).isEqualTo(term);
    assertThat(configurationOf(caller).force()).isTrue();
  }

  @Test
  void shouldAddTheFenceEntriesToTheOwnOnesAndNeverRemoveOne() {
    // given a fence entry that the voters have from a change
    final var cluster = startClusterWithPassive(true);
    final var leader = awaitLeader(cluster.all());
    final var members = membersOf(cluster, Type.ACTIVE);
    final var known = new FencedMember(MemberId.from("8"), 0L);
    assertThat(reconfigure(leader, members, List.of(known), 1L).status()).isEqualTo(Status.OK);

    // when a forced change brings another one, and a retry of it brings none
    final var added = new FencedMember(MemberId.from("9"), 0L);
    final var caller = cluster.voters.getFirst();
    assertThat(caller.forceConfigure(members, List.of(added), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));
    assertThat(caller.forceConfigure(members, List.of(), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));

    // then every voter has both entries
    cluster.voters.forEach(
        voter ->
            assertThat(configurationOf(voter).fenced()).containsExactlyInAnyOrder(known, added));
  }

  @Test
  void shouldAddTheFenceEntriesOfAForcedRequestToTheOnesOfTheReceiver() {
    // given a voter that has a fence entry that the sender of the request does not know
    final var cluster = startClusterWithPassive(true);
    final var leader = awaitLeader(cluster.all());
    final var members = membersOf(cluster, Type.ACTIVE);
    final var known = new FencedMember(MemberId.from("8"), 0L);
    assertThat(reconfigure(leader, members, List.of(known), 1L).status()).isEqualTo(Status.OK);
    final var receiver = cluster.voters.getLast();
    Awaitility.await("the receiver has the fence entry")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(configurationOf(receiver).fenced()).contains(known));

    // when a forced request carries another fence entry only
    final var added = new FencedMember(MemberId.from("9"), 0L);
    final var current = configurationOf(receiver);
    final var response =
        protocolFactory
            .newServerProtocol(MemberId.from("test-client"))
            .forceConfigure(
                idOf(receiver),
                ForceConfigureRequest.builder()
                    .withTerm(current.term())
                    .withIndex(current.index())
                    .withTime(Instant.now().toEpochMilli())
                    .withNewMembers(new HashSet<>(members))
                    .withFenced(new ArrayList<>(List.of(added)))
                    .withMembershipVersion(2L)
                    .from(idOf(leader))
                    .build())
            .orTimeout(30, TimeUnit.SECONDS)
            .join();

    // then the receiver has both entries
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(receiver).fenced()).containsExactlyInAnyOrder(known, added);
  }

  @Test
  void shouldKeepTheFenceEntriesOfAForcedChangeAfterTheNextNormalConfiguration() {
    // given a forced change with a fence entry
    final var cluster = startClusterWithPassive(true);
    final var fence = new FencedMember(MemberId.from("9"), 0L);
    final var members = membersOf(cluster, Type.ACTIVE);
    assertThat(
            cluster
                .voters
                .getFirst()
                .forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));
    final var leader = awaitLeader(cluster.all());

    // when the next normal configuration keeps the fence entry
    final var kept = reconfigure(leader, members, List.of(fence), 3L);

    // then it is accepted and has the entry, and one that drops it is refused
    assertThat(kept.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).fenced()).containsExactly(fence);
    assertThat(configurationOf(leader).force()).isFalse();
    assertThat(reconfigure(leader, members, List.of(), 4L).status()).isEqualTo(Status.ERROR);
    assertThat(configurationOf(leader).fenced()).containsExactly(fence);
  }

  @Test
  void shouldRejectADelayedForceAfterANewerNormalChange() {
    // given the leader has left a forced configuration and installed a newer membership version
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.passive;
    assertThat(caller.forceConfigure(members, List.of(), 2, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(10));
    final var leader = awaitLeader(cluster.voters);
    assertThat(reconfigure(leader, members, List.of(), 3).status()).isEqualTo(Status.OK);
    final var before = configurationOf(leader);
    final var term = leader.getTerm();

    // when an old force arrives late, even with a higher term
    final var stale =
        ForceConfigureRequest.builder()
            .from(idOf(caller))
            .withTerm(term + 1)
            .withIndex(before.index() - 1)
            .withTime(System.currentTimeMillis())
            .withMembershipVersion(2)
            .withNewMembers(new HashSet<>(members))
            .build();
    final var answer = protocols.get(idOf(caller)).forceConfigure(idOf(leader), stale).join();

    // then the old request neither steps the leader down nor replaces the configuration
    assertThat(answer.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    assertThat(leader.getTerm()).isEqualTo(term);
    assertThat(configurationOf(leader)).isSameAs(before);
  }

  @Test
  void shouldAcceptARetryOfTheForcedChangeWithTheSameTarget() {
    // given a forced change that completed
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var fence = new FencedMember(MemberId.from("9"), 0L);
    final var caller = cluster.voters.getFirst();
    // no election, which would leave the forced configuration before it is asserted
    cluster.voters.forEach(voter -> voter.disallowCampaigning().join());
    assertThat(caller.forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));
    final var index = configurationOf(caller).index();

    // when it is sent again
    final var retry = caller.forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION);

    // then it is accepted, and the configuration is the same
    assertThat(retry).succeedsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(caller).index()).isEqualTo(index);
    assertThat(configurationOf(caller).fenced()).containsExactly(fence);
  }

  @Test
  void shouldRefuseARetryWithAnotherTarget() {
    // given a forced change that completed
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.voters.getFirst();
    // no election, which would leave the forced configuration and let the retry start a new one
    cluster.voters.forEach(voter -> voter.disallowCampaigning().join());
    assertThat(caller.forceConfigure(members, List.of(), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));

    // when a retry has another incarnation for a member
    final var other =
        List.of(
            member(idOf(cluster.voters.get(0)), Type.ACTIVE, 0L),
            member(idOf(cluster.voters.get(1)), Type.ACTIVE, 0L),
            member(idOf(cluster.voters.get(2)), Type.ACTIVE, 1L),
            member(idOf(cluster.passive), Type.PASSIVE, 0L));

    // then the forced change fails, as another one is in progress
    assertThat(caller.forceConfigure(other, List.of(), 2L, FROM_OWN_CONFIGURATION))
        .failsWithin(Duration.ofSeconds(30))
        .withThrowableThat()
        .havingRootCause()
        .isInstanceOf(IllegalStateException.class)
        .withMessageContaining("A different forced configuration is already in progress");
  }

  @Test
  void shouldRefuseARetryWithTheSameMembersButAnotherFence() {
    // given a forced change that completed
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.voters.getFirst();
    // no election, which would leave the forced configuration and let the retry start a new one
    cluster.voters.forEach(voter -> voter.disallowCampaigning().join());
    assertThat(caller.forceConfigure(members, List.of(), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));

    // when a retry has the same members and membership version, but a new fence entry
    final var fence = new FencedMember(MemberId.from("9"), 0L);

    // then it fails instead of reporting a target as installed that is not
    assertThat(caller.forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION))
        .failsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(caller).fenced()).isEmpty();
  }

  @Test
  void shouldRefuseARetryWithTheSameMembersButAnotherVersion() {
    // given a forced change that completed
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.voters.getFirst();
    // no election, which would leave the forced configuration and let the retry start a new one
    cluster.voters.forEach(voter -> voter.disallowCampaigning().join());
    assertThat(caller.forceConfigure(members, List.of(), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));

    // when a retry has the same members and fence entries, but a new membership version
    final var retry = caller.forceConfigure(members, List.of(), 3L, FROM_OWN_CONFIGURATION);

    // then it fails instead of reporting a target as installed that is not
    assertThat(retry).failsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(caller).membershipVersion()).isEqualTo(2L);
  }

  @Test
  void shouldStillWaitForEveryMemberInADataPartition() {
    // given a data partition with a passive member that is down
    final var cluster = startClusterWithPassive(false);
    stop(cluster.passive);

    // when a voter forces the same members
    final var members = new HashMap<MemberId, Type>();
    cluster.voters.forEach(voter -> members.put(idOf(voter), Type.ACTIVE));
    members.put(idOf(cluster.passive), Type.PASSIVE);
    final var done = cluster.voters.getFirst().forceConfigure(members);

    // then the forced change fails, as it did before
    assertThat(done).failsWithin(Duration.ofSeconds(30));
  }

  @Test
  void shouldNotLetAVoterThatTheForceDemotedAndThatMissedItUndoTheForcedChange() {
    // given three voters, of which the leader cannot reach the last one
    final var all = startCluster(true, ID1, ID2, ID3);
    final var caller = awaitLeader(all);
    final var others = all.stream().filter(server -> server != caller).toList();
    final var kept = others.getFirst();
    final var demoted = others.getLast();
    protocols.get(idOf(caller)).disconnect(idOf(demoted));

    // when the leader forces a configuration in which the last voter is passive
    final var members =
        List.of(
            member(idOf(caller), Type.ACTIVE, 0L),
            member(idOf(kept), Type.ACTIVE, 0L),
            member(idOf(demoted), Type.PASSIVE, 0L));
    assertThat(caller.forceConfigure(members, List.of(), 2L, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(30));
    // the two voters do not reach each other, so the election is not a race of timeouts
    protocols.get(idOf(caller)).disconnect(idOf(kept));
    protocols.get(idOf(kept)).disconnect(idOf(caller));

    // then the demoted voter, which still has the old configuration, does not become the leader
    // and the voters keep it passive
    Awaitility.await("the demoted voter stays passive and does not lead")
        .during(Duration.ofSeconds(5))
        .atMost(Duration.ofSeconds(8))
        .untilAsserted(
            () -> {
              List.of(caller, kept)
                  .forEach(
                      voter ->
                          assertThat(configurationOf(voter).allMembers())
                              .filteredOn(member -> member.memberId().equals(idOf(demoted)))
                              .extracting(RaftMember::getType)
                              .containsExactly(Type.PASSIVE));
              assertThat(demoted.getRole()).isNotEqualTo(Role.LEADER);
            });
  }

  @Test
  void shouldRejectAForcedRequestOfAFencedSender() {
    // given voters that have a committed fence entry for member 9 with incarnation 0
    final var cluster = startClusterWithPassive(true);
    final var leader = awaitLeader(cluster.all());
    final var members = membersOf(cluster, Type.ACTIVE);
    final var fencedId = MemberId.from("9");
    assertThat(reconfigure(leader, members, List.of(new FencedMember(fencedId, 0L)), 1L).status())
        .isEqualTo(Status.OK);
    final var receiver = cluster.voters.getLast();
    Awaitility.await("the receiver has the fence entry")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(() -> assertThat(configurationOf(receiver).fenced()).isNotEmpty());
    final var termBefore = receiver.getTerm();

    // when the fenced member sends a forced request with a higher term and a valid target
    final var current = configurationOf(receiver);
    final var response =
        protocolFactory
            .newServerProtocol(fencedId)
            .forceConfigure(
                idOf(receiver),
                ForceConfigureRequest.builder()
                    .withTerm(termBefore + 10)
                    .withIndex(current.index())
                    .withTime(Instant.now().toEpochMilli())
                    .withNewMembers(new HashSet<>(members))
                    .withFenced(new ArrayList<>())
                    .withMembershipVersion(2L)
                    .from(fencedId)
                    .build())
            .orTimeout(30, TimeUnit.SECONDS)
            .join();

    // then it is rejected, and neither the configuration nor the term of the receiver changes
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(configurationOf(receiver).force()).isFalse();
    assertThat(receiver.getTerm()).isEqualTo(termBefore);
  }

  @Test
  void shouldLeadWithTheForcedConfigurationWhenAnUncommittedConfigurationIsTheLastEntry() {
    // given a leader that lost its voters and has an uncommitted joint configuration as last entry
    final var all = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(all);
    final var others = all.stream().filter(server -> server != leader).toList();
    others.forEach(this::stop);
    final var before = configurationOf(leader).index();
    sendReconfigure(
        leader,
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(others.get(0)), Type.ACTIVE, 0L),
            member(idOf(others.get(1)), Type.PASSIVE, 0L)),
        List.of(),
        1L);
    Awaitility.await("the joint configuration is appended")
        .until(() -> configurationOf(leader).index() > before);

    // when it forces itself as the only voter
    final var forced =
        leader.forceConfigure(
            List.of(
                member(idOf(leader), Type.ACTIVE, 0L),
                member(idOf(others.get(0)), Type.PASSIVE, 0L),
                member(idOf(others.get(1)), Type.PASSIVE, 0L)),
            List.of(),
            2L,
            FROM_OWN_CONFIGURATION);

    // then it leads and commits with the forced configuration
    assertThat(forced).succeedsWithin(Duration.ofSeconds(10));
    Awaitility.await("the caller leads again")
        .atMost(Duration.ofSeconds(15))
        .until(() -> leader.getRole() == Role.LEADER);
    assertThat(configurationOf(leader).allMembers())
        .filteredOn(member -> member.getType() == Type.ACTIVE)
        .extracting(RaftMember::memberId)
        .containsExactly(idOf(leader));
    assertThat(appendEntry(leader)).succeedsWithin(Duration.ofSeconds(10));
  }

  @Test
  void shouldForceAMembershipVersionThatIsNewerAsUnsigned() {
    // given a configuration with membership version Long.MAX_VALUE
    final var all = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(all);
    final var members = all.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList();
    assertThat(reconfigure(leader, members, List.of(), Long.MAX_VALUE).status())
        .isEqualTo(Status.OK);
    Awaitility.await("every member has the membership version")
        .until(
            () ->
                all.stream()
                    .allMatch(
                        server -> configurationOf(server).membershipVersion() == Long.MAX_VALUE));
    // no election, which would leave the forced configuration before it is asserted
    all.forEach(server -> server.disallowCampaigning().join());

    // when the next version as unsigned, which is negative as signed, is forced
    final var forced =
        leader.forceConfigure(members, List.of(), Long.MIN_VALUE, FROM_OWN_CONFIGURATION);

    // then it is accepted
    assertThat(forced).succeedsWithin(Duration.ofSeconds(10));
    assertThat(configurationOf(leader).membershipVersion()).isEqualTo(Long.MIN_VALUE);
  }

  @Test
  void shouldNotReinstallADelayedForceWithTheSameVersionAfterTheExit() {
    // given the forced configuration has been left by a normal one with the same version
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.passive;
    assertThat(caller.forceConfigure(members, List.of(), 2, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(10));
    final var leader = awaitLeader(cluster.voters);
    Awaitility.await("every member has left the forced configuration")
        .atMost(Duration.ofSeconds(20))
        .until(() -> cluster.all().stream().noneMatch(server -> configurationOf(server).force()));
    final var follower =
        cluster.voters.stream().filter(server -> server != leader).findFirst().orElseThrow();
    final var before = configurationOf(follower);

    // when the force request arrives late at a follower, and another with a different target
    final var sameTarget = delayedForce(caller, follower, before, members);
    final var otherMembers = new ArrayList<>(members);
    otherMembers.set(otherMembers.size() - 1, member(idOf(caller), Type.PASSIVE, 1L));
    final var otherTarget = delayedForce(caller, follower, before, otherMembers);

    // then the same target is acknowledged, the other is rejected, and neither is installed
    assertThat(sameTarget.status()).isEqualTo(Status.OK);
    assertThat(otherTarget.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(follower)).isSameAs(before);
  }

  @Test
  void shouldNotDeposeTheLeaderWithADelayedForceWithTheSameVersionAfterTheExit() {
    // given the forced configuration has been left by a normal one with the same version
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.passive;
    assertThat(caller.forceConfigure(members, List.of(), 2, FROM_OWN_CONFIGURATION))
        .succeedsWithin(Duration.ofSeconds(10));
    final var leader = awaitLeader(cluster.voters);
    Awaitility.await("every member has left the forced configuration")
        .atMost(Duration.ofSeconds(20))
        .until(() -> cluster.all().stream().noneMatch(server -> configurationOf(server).force()));
    final var before = configurationOf(leader);
    final var term = leader.getTerm();

    // when the force request arrives late at the leader
    final var answer = delayedForce(caller, leader, before, members);

    // then it is acknowledged, and the leader neither steps down nor changes its term
    assertThat(answer.status()).isEqualTo(Status.OK);
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    assertThat(leader.getTerm()).isEqualTo(term);
  }

  @Test
  void shouldAcknowledgeADelayedForceOnlyOnceTheExitIsStored() {
    // given a voter that missed the force and got the exit of the new leader ahead of its entry
    final var cluster = startClusterWithPassive(true);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var caller = cluster.passive;
    final var lagging = cluster.voters.getLast();
    final var fence = new FencedMember(MemberId.from("9"), 0L);
    lagging.disallowCampaigning().join();
    final var forceReachesLagging = new AtomicBoolean(false);
    protocols
        .get(idOf(caller))
        .interceptDelivery(
            ForceConfigureRequest.class,
            (receiver, request) ->
                receiver.equals(idOf(lagging)) && !forceReachesLagging.get()
                    ? CompletableFuture.failedFuture(new ConnectException())
                    : CompletableFuture.completedFuture(null));
    final var appendsReachLagging = new AtomicBoolean(false);
    for (final var voter : cluster.voters.subList(0, 2)) {
      // the caller keeps its forced configuration, so that a retry sends the same request
      protocols.get(idOf(voter)).disconnect(idOf(caller));
      protocols
          .get(idOf(voter))
          .interceptDelivery(
              VersionedAppendRequest.class,
              (receiver, request) ->
                  receiver.equals(idOf(lagging)) && !appendsReachLagging.get()
                      ? CompletableFuture.failedFuture(new ConnectException())
                      : CompletableFuture.completedFuture(null));
    }
    assertThat(caller.forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION))
        .failsWithin(Duration.ofSeconds(30));
    Awaitility.await("the lagging voter has the exit in memory")
        .atMost(Duration.ofSeconds(30))
        .until(
            () -> {
              final var configuration = configurationOf(lagging);
              return !configuration.force() && configuration.membershipVersion() == 2L;
            });

    // when the retry reaches it before and after it stored the exit
    forceReachesLagging.set(true);
    final var beforeStored =
        caller.forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION);
    assertThat(beforeStored).failsWithin(Duration.ofSeconds(30));
    final var storedBeforeAck = storedConfigurationOf(lagging);
    appendsReachLagging.set(true);
    Awaitility.await("the lagging voter has stored the exit")
        .atMost(Duration.ofSeconds(30))
        .until(() -> storedConfigurationOf(lagging).membershipVersion() == 2L);
    final var afterStored =
        caller.forceConfigure(members, List.of(fence), 2L, FROM_OWN_CONFIGURATION);

    // then only the second is acknowledged, and the voter has stored the fence entry
    assertThat(storedBeforeAck.fenced()).doesNotContain(fence);
    assertThat(afterStored).succeedsWithin(Duration.ofSeconds(30));
    assertThat(storedConfigurationOf(lagging).fenced()).contains(fence);
    Awaitility.await("the lagging voter has the configuration of the others")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(configurationOf(lagging).index())
                    .isEqualTo(configurationOf(cluster.voters.getFirst()).index()));
  }

  @Test
  void shouldForceFromAnExecutorThatMissedANewerConfigurationWithTheSameVersion() {
    // given a passive executor that missed a change that kept membership version 1
    final var cluster = startClusterWithPassive(true);
    final var leader = cluster.voters.get(0);
    final var survivor = cluster.voters.get(1);
    final var lost = cluster.voters.get(2);
    final var executor = cluster.passive;
    cluster.voters.forEach(voter -> protocols.get(idOf(voter)).disconnect(idOf(executor)));
    final var known = new FencedMember(MemberId.from("9"), 0L);
    assertThat(reconfigure(leader, membersOf(cluster, Type.ACTIVE), List.of(known), 1L).status())
        .isEqualTo(Status.OK);
    Awaitility.await("the survivor has the newer configuration")
        .atMost(Duration.ofSeconds(20))
        .until(() -> configurationOf(survivor).index() > configurationOf(executor).index() + 1);
    final var newest = configurationOf(survivor);
    stop(leader);
    stop(lost);

    // when the executor forces the target that it built from the newer configuration
    final var target =
        List.of(member(idOf(survivor), Type.ACTIVE, 0L), member(idOf(executor), Type.PASSIVE, 0L));
    final var fences =
        List.of(known, new FencedMember(idOf(leader), 0L), new FencedMember(idOf(lost), 0L));
    final var forced = executor.forceConfigure(target, fences, 1L, newest.index());

    // then the survivor installs it, instead of taking it for a delayed request
    assertThat(forced).succeedsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(executor).index()).isGreaterThan(newest.index());
    Awaitility.await("the survivor leads with the forced configuration")
        .atMost(Duration.ofSeconds(20))
        .until(() -> survivor.getRole() == Role.LEADER);
    assertThat(configurationOf(survivor).fenced()).containsAll(fences);
  }

  @Test
  void shouldNotLetAStaleTargetOfTheCallerReplaceANewerConfigurationWithTheSameVersion() {
    // given the passive caller has a newer configuration with the version that a target was built
    // for, as the leader demoted a voter since
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.passive;
    final var staleBase = configurationOf(caller).index();
    final var staleTarget = membersOf(cluster, Type.ACTIVE);
    final var newerMembers = new ArrayList<>(staleTarget);
    newerMembers.set(
        cluster.voters.size() - 1, member(idOf(cluster.voters.getLast()), Type.PASSIVE, 0L));
    final var newer = awaitNormalChangeOnTheCaller(cluster, newerMembers);

    // when the caller forces the stale target, and the newer members, with the stale base
    final var stale = caller.forceConfigure(staleTarget, List.of(), 1L, staleBase);
    final var sameAsNewer = caller.forceConfigure(newerMembers, List.of(), 1L, staleBase);

    // then the stale target is rejected, the newer members are acknowledged, and no member
    // installs a forced configuration
    assertThat(stale)
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class);
    assertThat(sameAsNewer).succeedsWithin(Duration.ofSeconds(5));
    assertThat(configurationOf(caller)).isSameAs(newer);
    cluster.all().forEach(server -> assertThat(configurationOf(server).force()).isFalse());
  }

  @Test
  void shouldNotLetATargetBuiltFromTheBootstrapConfigurationReplaceANewerConfiguration() {
    // given the passive caller has a newer configuration with the version of the target, which
    // was built from the bootstrap configuration, whose index is 0
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.passive;
    final var staleTarget = membersOf(cluster, Type.ACTIVE);
    final var newerMembers = new ArrayList<>(staleTarget);
    newerMembers.set(
        cluster.voters.size() - 1, member(idOf(cluster.voters.getLast()), Type.PASSIVE, 0L));
    final var newer = awaitNormalChangeOnTheCaller(cluster, newerMembers);
    final var bootstrapIndex = 0L;

    // when the caller forces the stale target with the bootstrap index as its base
    final var stale =
        caller.forceConfigure(staleTarget, List.of(), newer.membershipVersion(), bootstrapIndex);

    // then it is answered as a stale target, and no member installs a forced configuration
    assertThat(stale)
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class)
        .withMessageContaining("already has with other members or fences");
    assertThat(configurationOf(caller)).isSameAs(newer);
    cluster.all().forEach(server -> assertThat(configurationOf(server).force()).isFalse());
  }

  @Test
  void shouldForceATargetFromTheOwnConfigurationWithTheSameVersion() {
    // given the passive caller has a committed configuration that a normal change made
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.passive;
    final var members = membersOf(cluster, Type.ACTIVE);
    members.set(
        cluster.voters.size() - 1, member(idOf(cluster.voters.getLast()), Type.PASSIVE, 0L));
    final var newer = awaitNormalChangeOnTheCaller(cluster, members);
    // no election, which would leave the forced configuration before it is asserted
    cluster.voters.forEach(voter -> voter.disallowCampaigning().join());

    // when it forces its own members with the same version, built from its own configuration
    final var forced = caller.forceConfigure(members, List.of(), 1L, FROM_OWN_CONFIGURATION);

    // then it is not taken for a delayed change, and it is installed after the own configuration
    assertThat(forced).succeedsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(caller).force()).isTrue();
    assertThat(configurationOf(caller).index()).isGreaterThan(newer.index());
  }

  @Test
  void shouldRejectATargetThatNamesAnotherIncarnationOfAPassiveCallerOrFencesIt() {
    // given a passive caller
    final var cluster = startClusterWithPassive(true);
    final var caller = cluster.passive;
    final var before = configurationOf(caller);
    final var members = membersOf(cluster, Type.ACTIVE);
    final var otherIncarnation = new ArrayList<>(members);
    otherIncarnation.set(members.size() - 1, member(idOf(caller), Type.PASSIVE, 7L));

    // when a target names it with another incarnation, or fences its own incarnation
    final var wrongLife =
        caller.forceConfigure(otherIncarnation, List.of(), 2L, FROM_OWN_CONFIGURATION);
    final var fenced =
        caller.forceConfigure(
            members, List.of(new FencedMember(idOf(caller), 0L)), 2L, FROM_OWN_CONFIGURATION);

    // then both are rejected before anything changes
    for (final var result : List.of(wrongLife, fenced)) {
      assertThat(result)
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalStateException.class);
    }
    assertThat(configurationOf(caller)).isSameAs(before);
    assertThat(caller.getContext().isFenced()).isFalse();
    cluster.all().forEach(server -> assertThat(configurationOf(server).force()).isFalse());
  }

  @Test
  void shouldRejectATargetThatOmitsTheCaller() {
    // given a leader of three voters
    final var all = startCluster(true, ID1, ID2, ID3);
    final var caller = awaitLeader(all);
    final var others = all.stream().filter(server -> server != caller).toList();
    final var before = configurationOf(caller);

    // when it forces a target without itself, which would reject its retries
    final var target =
        List.of(
            member(idOf(others.get(0)), Type.ACTIVE, 0L),
            member(idOf(others.get(1)), Type.ACTIVE, 0L));
    final var forced = caller.forceConfigure(target, List.of(), 2L, FROM_OWN_CONFIGURATION);

    // then it is rejected before anything changes
    assertThat(forced)
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class);
    assertThat(caller.getRole()).isEqualTo(Role.LEADER);
    assertThat(configurationOf(caller)).isSameAs(before);
    others.forEach(other -> assertThat(configurationOf(other).force()).isFalse());
  }

  @Test
  void shouldRejectATargetWithTheSameMemberTwice() {
    // given a leader of three voters
    final var all = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(all);
    final var before = configurationOf(leader);
    final var members = all.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList();

    // when a target has a member twice, with another type or another incarnation
    final var otherType = new ArrayList<>(members);
    otherType.add(member(idOf(leader), Type.PASSIVE, 0L));
    final var otherIncarnation = new ArrayList<>(members);
    otherIncarnation.add(member(idOf(leader), Type.ACTIVE, 1L));

    // then both are rejected, and the configuration is unchanged
    for (final var target : List.of(otherType, otherIncarnation)) {
      assertThat(leader.forceConfigure(target, List.of(), 2L, FROM_OWN_CONFIGURATION))
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withRootCauseInstanceOf(IllegalArgumentException.class);
    }
    assertThat(configurationOf(leader)).isSameAs(before);
  }

  @Test
  void shouldRejectAForcedChangeOfAFencedCaller() {
    // given a voter that has been fenced
    final var all = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(all);
    final var caller = all.stream().filter(server -> server != leader).findFirst().orElseThrow();
    final var members = all.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList();
    onRaftThread(
        caller,
        () -> {
          caller.getContext().onFenced("fenced by the test");
          return null;
        });
    final var before = configurationOf(caller);

    // when it forces a configuration
    final var forced = caller.forceConfigure(members, List.of(), 2L, FROM_OWN_CONFIGURATION);

    // then it is rejected, and neither it nor the others install it
    assertThat(forced)
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class);
    assertThat(configurationOf(caller)).isSameAs(before);
    all.forEach(server -> assertThat(configurationOf(server).force()).isFalse());
  }

  private ForceConfigureResponse delayedForce(
      final RaftServer caller,
      final RaftServer receiver,
      final Configuration current,
      final List<RaftMember> members) {
    final var request =
        ForceConfigureRequest.builder()
            .from(idOf(caller))
            .withTerm(receiver.getTerm())
            .withIndex(current.index() - 1)
            .withTime(System.currentTimeMillis())
            .withMembershipVersion(2)
            .withNewMembers(new HashSet<>(members))
            .build();
    request.stampIncarnation(0L);
    return protocols
        .get(idOf(caller))
        .forceConfigure(idOf(receiver), request)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
  }

  /** Makes a normal change with membership version 1, and waits until the passive member has it. */
  private Configuration awaitNormalChangeOnTheCaller(
      final Cluster cluster, final List<RaftMember> members) {
    final var leader = cluster.voters.getFirst();
    assertThat(reconfigure(leader, members, List.of(), 1L).status()).isEqualTo(Status.OK);
    Awaitility.await("the passive member has the committed configuration of the leader")
        .atMost(Duration.ofSeconds(20))
        .until(
            () ->
                configurationOf(cluster.passive).index() == configurationOf(leader).index()
                    && !configurationOf(cluster.passive).requiresJointConsensus()
                    && onRaftThread(
                        cluster.passive,
                        () ->
                            cluster.passive.getContext().getCluster().isConfigurationCommitted()));
    return configurationOf(cluster.passive);
  }

  /** Three voters and a passive member: the leader first, then the other voters ordered by id. */
  private Cluster startClusterWithPassive(final boolean systemPartition) {
    final var all = startCluster(systemPartition, ID1, ID2, ID3, ID4);
    final var leader = awaitLeader(all);
    final var others =
        all.stream()
            .filter(server -> server != leader)
            .sorted(Comparator.comparing(server -> idOf(server).id()))
            .toList();
    // the last of the others becomes the passive member
    final var passive = others.getLast();
    final var voters = new LinkedList<RaftServer>();
    voters.add(leader);
    voters.addAll(others.subList(0, others.size() - 1));
    final var cluster = new Cluster(voters, passive);
    final var members =
        cluster.all().stream()
            .map(server -> member(idOf(server), server == passive ? Type.PASSIVE : Type.ACTIVE, 0L))
            .toList();
    assertThat(reconfigure(leader, members, List.of(), 1L).status()).isEqualTo(Status.OK);
    Awaitility.await("every member has the passive member")
        .atMost(Duration.ofSeconds(20))
        .untilAsserted(
            () ->
                cluster
                    .all()
                    .forEach(
                        server ->
                            assertThat(configurationOf(server).newMembers())
                                .extracting(RaftMember::memberId, RaftMember::getType)
                                .contains(tuple(idOf(passive), Type.PASSIVE))));
    return cluster;
  }

  private List<RaftMember> membersOf(final Cluster cluster, final Type voterType) {
    final var members = new LinkedList<RaftMember>();
    cluster.voters.forEach(voter -> members.add(member(idOf(voter), voterType, 0L)));
    members.add(member(idOf(cluster.passive), Type.PASSIVE, 0L));
    return members;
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
          Arrays.stream(ids).filter(other -> !other.equals(id)).toArray(MemberId[]::new);
      created.add(createServer(id, systemPartition, others));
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

  private ReconfigureResponse reconfigure(
      final RaftServer leader,
      final List<RaftMember> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    return sendReconfigure(leader, members, fenced, membershipVersion)
        .orTimeout(30, TimeUnit.SECONDS)
        .join();
  }

  private CompletableFuture<ReconfigureResponse> sendReconfigure(
      final RaftServer leader,
      final List<RaftMember> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    final var configuration = configurationOf(leader);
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
    return onRaftThread(server, () -> server.getContext().getCluster().getConfiguration());
  }

  private static Configuration storedConfigurationOf(final RaftServer server) {
    return onRaftThread(server, () -> server.getContext().getMetaStore().loadConfiguration());
  }

  private void stop(final RaftServer server) {
    server.shutdown().join();
    servers.remove(server);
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
    // a leader that waits for an old voter does not step down while the test looks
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

  private record Cluster(List<RaftServer> voters, RaftServer passive) {
    List<RaftServer> all() {
      final var all = new LinkedList<>(voters);
      all.add(passive);
      return all;
    }
  }
}
