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
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.LeaveRequest;
import io.atomix.raft.protocol.RaftResponse.Status;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TestRaftProtocolFactory;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.system.Configuration;
import io.camunda.zeebe.util.FileUtil;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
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
 * The replacement of the incarnation of a member, and the fence entries that the end of a joint
 * phase adds, in the system partition. The data partitions fence nobody.
 */
final class RaftReplacementTest {

  private static final MemberId ID1 = MemberId.from("1");
  private static final MemberId ID2 = MemberId.from("2");
  private static final MemberId ID3 = MemberId.from("3");
  private static final MemberId ID4 = MemberId.from("4");
  private static final MemberId ID5 = MemberId.from("5");

  private final TestRaftProtocolFactory protocolFactory = new TestRaftProtocolFactory();
  private final List<RaftServer> servers = new LinkedList<>();
  private final Map<MemberId, TestRaftServerProtocol> protocols = new HashMap<>();
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  @TempDir private Path tmp;

  @Test
  void shouldAnswerWithTheFenceListOfTheConfigurationThatEndsTheJointPhase() {
    // given a cluster of three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var leaving = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var staying = idOf(votersOtherThan(cluster, leader, 1).getFirst());

    // when a change removes a voter
    final var response =
        reconfigure(
            leader,
            List.of(member(idOf(leader), Type.ACTIVE, 0L), member(staying, Type.ACTIVE, 0L)),
            List.of(),
            1L);

    // then the response describes the configuration at its index, which fences the removed voter
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(response.index()).isEqualTo(configurationOf(leader).index());
    assertThat(response.fenced()).containsExactlyElementsOf(configurationOf(leader).fenced());
  }

  @Test
  void shouldAcceptTheNextChangeBuiltFromTheResponseOfARemoval() {
    // given a new leader whose term differs from the last configuration's term
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4);
    final var first = awaitLeader(cluster);
    stop(first);
    cluster.remove(first);
    final var leader = awaitLeader(cluster);
    assertThat(leader.getTerm()).isGreaterThan(configurationOf(leader).term());
    final var staying = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var demoted = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var removal =
        reconfigure(
            leader,
            List.of(
                member(idOf(leader), Type.ACTIVE, 0L),
                member(staying, Type.ACTIVE, 0L),
                member(demoted, Type.ACTIVE, 0L)),
            List.of(),
            1L);
    assertThat(removal.status()).isEqualTo(Status.OK);
    assertThat(removal.term()).isEqualTo(configurationOf(leader).term());
    assertThat(removal.timestamp()).isEqualTo(configurationOf(leader).time());

    // when the requester makes its next change from what the response told it
    final var next =
        protocolFactory
            .newServerProtocol(MemberId.from("test-client-" + System.nanoTime()))
            .reconfigure(
                idOf(leader),
                ReconfigureRequest.builder()
                    .withIndex(removal.index())
                    .withTerm(removal.term())
                    .withMembers(
                        List.of(
                            member(idOf(leader), Type.ACTIVE, 0L),
                            member(staying, Type.ACTIVE, 0L),
                            member(demoted, Type.PASSIVE, 0L)))
                    .withFenced(removal.fenced())
                    .withMembershipVersion(removal.membershipVersion())
                    .from(idOf(leader).id())
                    .build())
            .orTimeout(30, TimeUnit.SECONDS)
            .join();

    // then it is accepted
    assertThat(next.status()).describedAs("error %s", next.error()).isEqualTo(Status.OK);
  }

  @Test
  void shouldAnswerAChangeOfADataPartitionWithTheIndexAndTermOfItsFinalEntry() {
    // given a data partition whose leader has another term than the last configuration
    final var cluster = startCluster(false, ID1, ID2, ID3, ID4);
    final var first = awaitLeader(cluster);
    stop(first);
    cluster.remove(first);
    final var leader = awaitLeader(cluster);
    assertThat(leader.getTerm()).isGreaterThan(configurationOf(leader).term());

    // when a change removes the stopped voter
    final var response =
        reconfigure(
            leader,
            cluster.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList(),
            List.of(),
            0L);

    // then the index and term identify the final entry, which the next change builds on
    assertThat(response.status()).describedAs("%s", response.error()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).requiresJointConsensus()).isFalse();
    assertThat(response.index()).isEqualTo(configurationOf(leader).index());
    assertThat(response.term()).isEqualTo(configurationOf(leader).term());
  }

  @AfterEach
  void cleanup() {
    for (final var server : servers) {
      server.shutdown().join();
    }
  }

  @Test
  void shouldReplaceTheIncarnationOfAVoterAndFenceTheOldOne() {
    // given three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var voters = votersOtherThan(cluster, leader, 1);
    final var replaced = idOf(votersOtherThan(cluster, leader, 2).getFirst());

    // when one change replaces a voter with a new passive incarnation
    final var members =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(voters.getFirst()), Type.ACTIVE, 0L),
            member(replaced, Type.PASSIVE, 1L));
    final var response = reconfigure(leader, members, List.of(), 1L);

    // then the old incarnation is out and fenced, and the new one is a passive member
    assertThat(response.status()).isEqualTo(Status.OK);
    final var configuration = configurationOf(leader);
    assertThat(configuration.requiresJointConsensus()).isFalse();
    assertThat(configuration.newMembers())
        .extracting(RaftMember::memberId, RaftMember::getType, RaftMember::incarnation)
        .containsExactlyInAnyOrder(
            tuple(idOf(leader), Type.ACTIVE, 0L),
            tuple(idOf(voters.getFirst()), Type.ACTIVE, 0L),
            tuple(replaced, Type.PASSIVE, 1L));
    assertThat(configuration.fenced()).containsExactly(new FencedMember(replaced, 0L));
  }

  @Test
  void shouldReplaceAVoterThatLostItsDataAndLetItsNewIncarnationBePromotedAndLeave()
      throws IOException {
    // given three voters, one of which lost its data and starts again without a configuration
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var staying =
        member(idOf(votersOtherThan(cluster, leader, 1).getFirst()), Type.ACTIVE, 0L);
    final var lost = votersOtherThan(cluster, leader, 2).getFirst();
    final var lostId = idOf(lost);
    final var local = member(idOf(leader), Type.ACTIVE, 0L);
    stop(lost);
    FileUtil.deleteFolder(tmp.resolve(lostId.id()));
    final var replacement = createServer(lostId, true, idOf(leader), staying.memberId());
    replacement.startWithoutConfiguration().join();
    final long incarnation =
        onRaftThread(replacement, replacement.getContext()::getLocalIncarnation);

    // when a change replaces the voter with its new incarnation as a passive member
    final var replaced =
        reconfigure(
            leader,
            List.of(local, staying, member(lostId, Type.PASSIVE, incarnation)),
            List.of(),
            1L);

    // then the new incarnation takes the configuration and catches up
    assertThat(replaced.status()).isEqualTo(Status.OK);
    assertThat(replaced.fenced()).containsExactly(new FencedMember(lostId, 0L));
    final var index = appendEntry(leader).orTimeout(10, TimeUnit.SECONDS).join();
    Awaitility.await("the new incarnation has the entries of the leader")
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                replacement.getRole() == Role.PASSIVE
                    && onRaftThread(replacement, replacement.getContext()::getCommitIndex)
                        >= index);

    // and it can be promoted to a voter
    final var promoted =
        reconfigure(
            leader,
            List.of(local, staying, member(lostId, Type.ACTIVE, incarnation)),
            List.copyOf(replaced.fenced()),
            2L);
    assertThat(promoted.status()).isEqualTo(Status.OK);
    Awaitility.await("the new incarnation is a voter")
        .atMost(Duration.ofSeconds(30))
        .until(() -> replacement.getRole() == Role.FOLLOWER);

    // and it can leave
    assertThat(replacement.leave()).succeedsWithin(Duration.ofSeconds(30));
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::memberId)
        .doesNotContain(lostId);
  }

  @Test
  void shouldReplaceTheIncarnationOfAPassiveMember() {
    // given a passive member
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var other = votersOtherThan(cluster, leader, 1).getFirst();
    final var passive = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var withPassive =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(other), Type.ACTIVE, 0L),
            member(passive, Type.PASSIVE, 0L));
    assertThat(reconfigure(leader, withPassive, List.of(), 1L).status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).fenced()).isEmpty();

    // when the next change gives it a new incarnation
    final var replaced =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(other), Type.ACTIVE, 0L),
            member(passive, Type.PASSIVE, 1L));
    final var premature = reconfigure(leader, replaced, List.of(new FencedMember(passive, 0L)), 2L);
    final var alreadyFenced =
        reconfigure(leader, replaced, List.of(new FencedMember(passive, 1L)), 2L);
    final var response = reconfigure(leader, replaced, List.of(), 2L);

    // then the old incarnation is fenced, and not the new one
    assertThat(premature.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(alreadyFenced.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).fenced()).containsExactly(new FencedMember(passive, 0L));
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::memberId, RaftMember::incarnation)
        .contains(tuple(passive, 1L));
  }

  @Test
  void shouldNotCountTheAnswersOfTheNewIncarnationForTheOldVoterInTheJointPhase() {
    // given three voters, of which one is cut off, so that the old quorum needs the third
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var silent = votersOtherThan(cluster, leader, 1).getFirst();
    final var replaced = votersOtherThan(cluster, leader, 2).getFirst();
    protocolFactory.partition(idOf(silent));
    // and the third answers as a new incarnation, as it does after it lost its data
    setLocalIncarnation(replaced, 1L);

    // when a change replaces it, and removes the voter that is cut off
    final var members =
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(idOf(replaced), Type.PASSIVE, 1L));
    final var response = submitReconfigure(leader, members, List.of(), 1L);

    // then the joint configuration does not commit, and it fences nobody yet
    Awaitility.await("the joint configuration was appended")
        .atMost(Duration.ofSeconds(10))
        .until(() -> configurationOf(leader).requiresJointConsensus());
    Awaitility.await("the leader keeps waiting for the old voters")
        .during(Duration.ofSeconds(2))
        .atMost(Duration.ofSeconds(10))
        .until(() -> !response.isDone());
    assertThat(configurationOf(leader).fenced()).isEmpty();

    // and the change completes when the old voter that was cut off answers again
    protocolFactory.heal(idOf(silent));
    assertThat(response.orTimeout(20, TimeUnit.SECONDS).join().status()).isEqualTo(Status.OK);

    // and the configuration that ends the joint phase fences both of the incarnations that left
    final var configuration = configurationOf(leader);
    assertThat(configuration.requiresJointConsensus()).isFalse();
    assertThat(configuration.fenced())
        .containsExactlyInAnyOrder(
            new FencedMember(idOf(silent), 0L), new FencedMember(idOf(replaced), 0L));
  }

  @Test
  void shouldFenceAMemberThatLeavesOnlyInTheConfigurationThatEndsTheJointPhase() {
    // given a cluster of three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var leaving = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var staying = idOf(votersOtherThan(cluster, leader, 1).getFirst());

    // when a change removes a voter
    final var members =
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(staying, Type.ACTIVE, 0L));
    final var response = reconfigure(leader, members, List.of(), 1L);

    // then it is fenced with its incarnation
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).fenced()).containsExactly(new FencedMember(leaving, 0L));
  }

  @Test
  void shouldFenceTheRemovedMemberWhenANewLeaderEndsTheJointPhase() {
    // given five voters, and a leader that appends the joint configuration of a removal, which the
    // others get, but that does not get their answers
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4, ID5);
    final var leader = awaitLeader(cluster);
    final var others = cluster.stream().filter(server -> server != leader).toList();
    final var leaving = idOf(others.getLast());
    final var staying = others.subList(0, others.size() - 1);
    // the answers to the appends of the leader are lost
    protocols
        .get(idOf(leader))
        .interceptResponse(AppendResponse.class, r -> new CompletableFuture<>());
    final var members = new ArrayList<RaftMember>();
    members.add(member(idOf(leader), Type.ACTIVE, 0L));
    staying.forEach(server -> members.add(member(idOf(server), Type.ACTIVE, 0L)));
    sendReconfigure(leader, members, List.of(), 1L);
    Awaitility.await("the others have the joint configuration")
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                staying.stream()
                    .allMatch(server -> configurationOf(server).requiresJointConsensus()));

    // when the leader stops
    stop(leader);

    // then the new leader ends the joint phase, and the configuration fences the removed member
    Awaitility.await("the new leader ended the joint phase and fenced the removed member")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(staying)
                    .allSatisfy(
                        server -> {
                          final var configuration = configurationOf(server);
                          assertThat(configuration.requiresJointConsensus()).isFalse();
                          assertThat(configuration.fenced())
                              .containsExactly(new FencedMember(leaving, 0L));
                          assertThat(onRaftThread(server, server.getContext()::getCommitIndex))
                              .isGreaterThanOrEqualTo(configuration.index());
                        }));
  }

  @Test
  void shouldNotFenceARemovedMemberOfADataPartition() {
    // given a partition that is not the system partition
    final var cluster = startCluster(false, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var staying = idOf(votersOtherThan(cluster, leader, 1).getFirst());

    // when a change removes a voter
    final var response =
        reconfigure(
            leader,
            List.of(member(idOf(leader), Type.ACTIVE, 0L), member(staying, Type.ACTIVE, 0L)),
            List.of(),
            0L);

    // then nobody is fenced
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).requiresJointConsensus()).isFalse();
    assertThat(configurationOf(leader).fenced()).isEmpty();
  }

  @Test
  void shouldRejectATargetWithAFencedVoter() {
    // given a cluster
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var voter = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var members =
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(voter, Type.ACTIVE, 0L));

    // when the target fences one of its voters
    final var response = reconfigure(leader, members, List.of(new FencedMember(voter, 0L)), 1L);

    // then it is rejected and the configuration is as before
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(leader).fenced()).isEmpty();
    assertThat(configurationOf(leader).newMembers()).hasSize(3);
  }

  @Test
  void shouldRejectATargetThatFencesAVoterThatItRemoves() {
    // given a cluster of three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var staying = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var leaving = idOf(votersOtherThan(cluster, leader, 2).getFirst());

    // when a change removes a voter and already fences it
    final var response =
        reconfigure(
            leader,
            List.of(member(idOf(leader), Type.ACTIVE, 0L), member(staying, Type.ACTIVE, 0L)),
            List.of(new FencedMember(leaving, 0L)),
            1L);

    // then it is rejected: the old members may need the voter for their majority
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(leader).fenced()).isEmpty();
    assertThat(configurationOf(leader).newMembers()).hasSize(3);
  }

  @Test
  void shouldRejectATargetThatRestoresAFencedIncarnationAsAVoter() {
    // given a voter that a change removed, and so fenced
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var staying =
        member(idOf(votersOtherThan(cluster, leader, 1).getFirst()), Type.ACTIVE, 0L);
    final var removed = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var local = member(idOf(leader), Type.ACTIVE, 0L);
    final var removal = reconfigure(leader, List.of(local, staying), List.of(), 1L);
    assertThat(removal.status()).isEqualTo(Status.OK);
    final var fenced = List.copyOf(removal.fenced());
    assertThat(fenced).containsExactly(new FencedMember(removed, 0L));

    // when a change adds the same incarnation as a voter again and keeps the fence list
    final var response =
        reconfigure(leader, List.of(local, staying, member(removed, Type.ACTIVE, 0L)), fenced, 2L);

    // then it is rejected: the member is not in the configuration, only its fence entry tells
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(response.error().message()).contains("fenced incarnation");
    assertThat(configurationOf(leader).newMembers()).hasSize(2);
  }

  @Test
  void shouldRejectATargetThatAddsAFencedIncarnationAsAPassiveMember() {
    // given a voter that a change removed, and so fenced
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var staying =
        member(idOf(votersOtherThan(cluster, leader, 1).getFirst()), Type.ACTIVE, 0L);
    final var removed = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var local = member(idOf(leader), Type.ACTIVE, 0L);
    final var removal = reconfigure(leader, List.of(local, staying), List.of(), 1L);
    assertThat(removal.status()).isEqualTo(Status.OK);
    final var fenced = List.copyOf(removal.fenced());
    assertThat(fenced).containsExactly(new FencedMember(removed, 0L));

    // when a change adds the same incarnation as a passive member again
    final var response =
        reconfigure(leader, List.of(local, staying, member(removed, Type.PASSIVE, 0L)), fenced, 2L);

    // then it is rejected: the leader would never replicate to it
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(response.error().message()).contains("fenced incarnation");
    assertThat(configurationOf(leader).newMembers()).hasSize(2);
  }

  @Test
  void shouldLetAPassiveMemberThatIsAlreadyFencedLeave() {
    // given a passive member that is fenced
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var stays = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var passive = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var withPassive =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(stays, Type.ACTIVE, 0L),
            member(passive, Type.PASSIVE, 0L));
    assertThat(reconfigure(leader, withPassive, List.of(), 1L).status()).isEqualTo(Status.OK);
    final var fence = List.of(new FencedMember(passive, 0L));
    assertThat(reconfigure(leader, withPassive, fence, 2L).status()).isEqualTo(Status.OK);

    // when it leaves
    final var leave =
        LeaveRequest.builder().withLeavingMember(member(passive, Type.PASSIVE, 0L)).build();
    final var response =
        protocolFactory
            .newServerProtocol(MemberId.from("test-client-" + System.nanoTime()))
            .leave(idOf(leader), leave)
            .orTimeout(30, TimeUnit.SECONDS)
            .join();

    // then the leave is accepted and the fence stays
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).fenced()).containsExactly(new FencedMember(passive, 0L));
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::memberId)
        .doesNotContain(passive);
  }

  @Test
  void shouldRejectMakingAMemberInactive() {
    // given a cluster of three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var removed = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var member = onRaftThread(leader, () -> leader.cluster().getMember(removed));

    // when the member is removed by making it inactive
    final var removal = member.remove();

    // then it is rejected: an inactive member stays in the configuration, and it is not fenced
    assertThat(removal)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withMessageContaining("INACTIVE");
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::memberId, RaftMember::getType)
        .contains(tuple(removed, Type.ACTIVE));
    assertThat(configurationOf(leader).fenced()).isEmpty();
  }

  @Test
  void shouldRemoveAVoterWhoseAcknowledgementTheOldMembersNeed() {
    // given four voters, one of them stopped
    final var cluster = startCluster(true, ID1, ID2, ID3, ID4);
    final var leader = awaitLeader(cluster);
    final var staying = votersOtherThan(cluster, leader, 1).getFirst();
    final var stopped = votersOtherThan(cluster, leader, 2).getFirst();
    final var leaving = idOf(votersOtherThan(cluster, leader, 3).getFirst());
    stop(stopped);

    // when a change removes a running voter, which the old members need for 3 of 4
    final var response =
        reconfigure(
            leader,
            List.of(
                member(idOf(leader), Type.ACTIVE, 0L),
                member(idOf(staying), Type.ACTIVE, 0L),
                member(idOf(stopped), Type.ACTIVE, 0L)),
            List.of(),
            1L);

    // then it ends, and the removed voter is fenced only by the configuration that ends it
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).requiresJointConsensus()).isFalse();
    assertThat(configurationOf(leader).fenced()).containsExactly(new FencedMember(leaving, 0L));
  }

  @Test
  void shouldRejectAReplacementThatIsNotPassive() {
    // given a cluster of three voters
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var voter = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var replaced = idOf(votersOtherThan(cluster, leader, 2).getFirst());

    // when a change replaces an incarnation by a voter
    final var asVoter =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(voter, Type.ACTIVE, 0L),
            member(replaced, Type.ACTIVE, 1L));
    final var response = reconfigure(leader, asVoter, List.of(), 1L);

    // then it is rejected, as the new incarnation has no data
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::incarnation)
        .containsOnly(0L);
  }

  @Test
  void shouldNotLowerTheFenceListOrTheMembershipVersionOfTheSystemPartition() {
    // given a configuration with a fence entry and a membership version
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var fence = new FencedMember(MemberId.from("9"), 5L);
    final var members =
        cluster.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList();
    assertThat(reconfigure(leader, members, List.of(fence), 5L).status()).isEqualTo(Status.OK);
    final var passiveMembers =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(idOf(votersOtherThan(cluster, leader, 1).getFirst()), Type.ACTIVE, 0L),
            member(idOf(votersOtherThan(cluster, leader, 2).getFirst()), Type.PASSIVE, 0L));

    // when a request made from an older view has a lower version or has no fence entry
    final var olderVersion = reconfigure(leader, passiveMembers, List.of(fence), 3L);
    final var olderFences = reconfigure(leader, passiveMembers, List.of(), 5L);

    // then both are rejected and the configuration is as before
    assertThat(olderVersion.status()).isEqualTo(Status.ERROR);
    assertThat(olderFences.status()).isEqualTo(Status.ERROR);
    assertThat(configurationOf(leader).fenced()).containsExactly(fence);
    assertThat(configurationOf(leader).membershipVersion()).isEqualTo(5L);
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::getType)
        .containsOnly(Type.ACTIVE);

    // and a change that keeps both is accepted
    assertThat(reconfigure(leader, passiveMembers, List.of(fence), 5L).status())
        .isEqualTo(Status.OK);
  }

  @Test
  void shouldTreatTheMembershipVersionOfTheSystemPartitionAsUnsigned() {
    // given a configuration with the highest signed membership version
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var members =
        cluster.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList();
    assertThat(reconfigure(leader, members, List.of(), Long.MAX_VALUE).status())
        .isEqualTo(Status.OK);

    // when a request raises the unsigned version from 2^63-1 to 2^63
    final var response = reconfigure(leader, members, List.of(), Long.MIN_VALUE);

    // then it is accepted, as the version is a uint64 in the log format
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).membershipVersion()).isEqualTo(Long.MIN_VALUE);
  }

  @Test
  void shouldRejectALowerMembershipVersionThanTheHighestUnsignedOne() {
    // given a configuration with the highest unsigned membership version, which is -1 as a long
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var members =
        cluster.stream().map(server -> member(idOf(server), Type.ACTIVE, 0L)).toList();
    assertThat(reconfigure(leader, members, List.of(), -1L).status()).isEqualTo(Status.OK);

    // when a request carries the version 0
    final var response = reconfigure(leader, members, List.of(), 0L);

    // then it is rejected as stale
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(configurationOf(leader).membershipVersion()).isEqualTo(-1L);
  }

  @Test
  void shouldRejectALeaveOfAReplacedIncarnation() {
    // given a voter replaced by a new passive incarnation
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var stays = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var replaced = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var replacement =
        reconfigure(
            leader,
            List.of(
                member(idOf(leader), Type.ACTIVE, 0L),
                member(stays, Type.ACTIVE, 0L),
                member(replaced, Type.PASSIVE, 1L)),
            List.of(),
            1L);
    assertThat(replacement.status()).isEqualTo(Status.OK);

    // when a late leave of the old incarnation arrives
    final var leave =
        LeaveRequest.builder().withLeavingMember(member(replaced, Type.ACTIVE, 0L)).build();
    final var response =
        protocolFactory
            .newServerProtocol(MemberId.from("test-client-" + System.nanoTime()))
            .leave(idOf(leader), leave)
            .orTimeout(30, TimeUnit.SECONDS)
            .join();

    // then it is rejected and the new incarnation stays
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::memberId, RaftMember::incarnation)
        .contains(tuple(replaced, 1L));
    assertThat(configurationOf(leader).fenced()).containsExactly(new FencedMember(replaced, 0L));
  }

  @Test
  void shouldRejectANewMemberThatDoesNotJoinAsPassive() {
    // given a cluster
    final var cluster = startCluster(true, ID1, ID2);
    final var leader = awaitLeader(cluster);
    final var voter = idOf(votersOtherThan(cluster, leader, 1).getFirst());

    // when a member that the configuration does not have is added as a voter
    final var response =
        reconfigure(
            leader,
            List.of(
                member(idOf(leader), Type.ACTIVE, 0L),
                member(voter, Type.ACTIVE, 0L),
                member(ID4, Type.ACTIVE, 7L)),
            List.of(),
            1L);

    // then it is rejected, as a new replica without data takes only a passive admission
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(response.error().message()).contains("join as PASSIVE");
    assertThat(configurationOf(leader).newMembers()).hasSize(2);
  }

  @Test
  void shouldRejectARemovedMemberThatRejoinsAsAVoterWithANewIncarnation() {
    // given a removed voter, which is fenced
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var stays = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var removed = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var staying =
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(stays, Type.ACTIVE, 0L));
    final var removal = reconfigure(leader, staying, List.of(), 1L);
    assertThat(removal.status()).isEqualTo(Status.OK);

    // when it rejoins as a voter with a new incarnation
    final var members = new ArrayList<>(staying);
    members.add(member(removed, Type.ACTIVE, 1L));
    final var response = reconfigure(leader, members, List.copyOf(removal.fenced()), 2L);

    // then it is rejected instead of getting stuck in the joint phase
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(leader).requiresJointConsensus()).isFalse();
    assertThat(configurationOf(leader).newMembers()).hasSize(2);
  }

  @Test
  void shouldRejectATargetThatDemotesAndFencesAVoter() {
    // given a cluster
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var stays = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var demoted = idOf(votersOtherThan(cluster, leader, 2).getFirst());

    // when the target demotes a voter and fences it in the same change
    final var response =
        reconfigure(
            leader,
            List.of(
                member(idOf(leader), Type.ACTIVE, 0L),
                member(stays, Type.ACTIVE, 0L),
                member(demoted, Type.PASSIVE, 0L)),
            List.of(new FencedMember(demoted, 0L)),
            1L);

    // then it is rejected, as the voter still counts for the old quorum in the joint phase
    assertThat(response.status()).isEqualTo(Status.ERROR);
    assertThat(response.error().type()).isEqualTo(RaftError.Type.CONFIGURATION_ERROR);
    assertThat(configurationOf(leader).fenced()).isEmpty();
    assertThat(configurationOf(leader).newMembers())
        .extracting(RaftMember::getType)
        .containsOnly(Type.ACTIVE);
  }

  @Test
  void shouldRemoveAPassiveMemberThatIsAlreadyFenced() {
    // given a passive member that is fenced
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var stays = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var passive = idOf(votersOtherThan(cluster, leader, 2).getFirst());
    final var withPassive =
        List.of(
            member(idOf(leader), Type.ACTIVE, 0L),
            member(stays, Type.ACTIVE, 0L),
            member(passive, Type.PASSIVE, 0L));
    assertThat(reconfigure(leader, withPassive, List.of(), 1L).status()).isEqualTo(Status.OK);
    final var fence = List.of(new FencedMember(passive, 0L));
    assertThat(reconfigure(leader, withPassive, fence, 2L).status()).isEqualTo(Status.OK);

    // when it is removed
    final var response =
        reconfigure(
            leader,
            List.of(member(idOf(leader), Type.ACTIVE, 0L), member(stays, Type.ACTIVE, 0L)),
            fence,
            3L);

    // then the removal is accepted and the fence stays
    assertThat(response.status()).isEqualTo(Status.OK);
    assertThat(configurationOf(leader).fenced()).containsExactly(new FencedMember(passive, 0L));
    assertThat(configurationOf(leader).newMembers()).hasSize(2);
  }

  @Test
  void shouldShareThePendingResponseWithARetryWhileTheFinalEntryIsUncommitted() {
    // given a removal whose final entry does not reach the followers
    final var cluster = startCluster(true, ID1, ID2, ID3);
    final var leader = awaitLeader(cluster);
    final var stays = idOf(votersOtherThan(cluster, leader, 1).getFirst());
    final var jointIndex =
        onRaftThread(leader, () -> leader.getContext().getLog().getLastIndex()) + 1;
    final var blocked = new AtomicBoolean(true);
    protocols
        .get(idOf(leader))
        .interceptRequest(
            VersionedAppendRequest.class,
            request ->
                blocked.get() && request.entries().stream().anyMatch(e -> e.index() > jointIndex)
                    ? CompletableFuture.failedFuture(new RuntimeException("dropped"))
                    : CompletableFuture.completedFuture(null));
    final var members =
        List.of(member(idOf(leader), Type.ACTIVE, 0L), member(stays, Type.ACTIVE, 0L));
    final var first = submitReconfigure(leader, members, List.of(), 1L);
    Awaitility.await("the final entry is appended")
        .atMost(Duration.ofSeconds(20))
        .until(() -> !configurationOf(leader).fenced().isEmpty());

    // when the requester retries the same change
    final var retry = submitReconfigure(leader, members, List.of(), 1L);

    // then it waits for the same change instead of being rejected
    blocked.set(false);
    final var firstResponse = first.orTimeout(30, TimeUnit.SECONDS).join();
    final var retryResponse = retry.orTimeout(30, TimeUnit.SECONDS).join();
    assertThat(retryResponse.status())
        .describedAs("%s", retryResponse.error())
        .isEqualTo(Status.OK);
    assertThat(retryResponse.index()).isEqualTo(firstResponse.index());
  }

  private static RaftMember member(final MemberId id, final Type type, final long incarnation) {
    return new DefaultRaftMember(id, type, Instant.now(), incarnation);
  }

  private static MemberId idOf(final RaftServer server) {
    return server.cluster().getLocalMember().memberId();
  }

  private static List<RaftServer> votersOtherThan(
      final List<RaftServer> cluster, final RaftServer leader, final int nth) {
    // the n-th other server, ordered by id, and the same call for the same n gives the same one
    final var others =
        cluster.stream()
            .filter(server -> server != leader)
            .sorted(Comparator.comparing(server -> idOf(server).id()))
            .toList();
    return List.of(others.get(nth - 1));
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

  /**
   * Submits the change on the Raft thread of the leader, without the timeout of a request that is
   * sent over the test protocol, for a change that the test keeps waiting on purpose.
   */
  private static CompletableFuture<ReconfigureResponse> submitReconfigure(
      final RaftServer leader,
      final List<RaftMember> members,
      final List<FencedMember> fenced,
      final long membershipVersion) {
    return onRaftThread(
        leader,
        () ->
            leader
                .getContext()
                .getRaftRole()
                .onReconfigure(
                    ReconfigureRequest.builder()
                        .withIndex(leader.getContext().getCluster().getConfiguration().index())
                        .withTerm(leader.getContext().getCluster().getConfigurationTerm())
                        .withMembers(members)
                        .withFenced(fenced)
                        .withMembershipVersion(membershipVersion)
                        .from(idOf(leader).id())
                        .build()));
  }

  private static Configuration configurationOf(final RaftServer server) {
    return onRaftThread(server, () -> server.getContext().getCluster().getConfiguration());
  }

  private static void setLocalIncarnation(final RaftServer server, final long incarnation) {
    onRaftThread(
        server,
        () -> {
          server.getContext().getCluster().setLocalIncarnation(incarnation);
          return null;
        });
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
}
