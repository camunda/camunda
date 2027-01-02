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
import io.atomix.raft.cluster.impl.RaftMemberContext;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.AbstractRaftRequest;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.TransferRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.storage.system.Configuration;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * How the leader and a candidate handle each kind of response of a member that answers as another
 * incarnation than the one of the configuration, with the messages delivered one step at a time.
 */
final class RaftIncarnationResponseTest {
  private static final List<MemberId> MEMBERS =
      List.of(MemberId.from("0"), MemberId.from("1"), MemberId.from("2"));

  @TempDir private Path directory;
  private ControllableRaftContexts raft;

  @BeforeEach
  void setUp() throws Exception {
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1));
  }

  @AfterEach
  void tearDown() throws IOException {
    raft.shutdown();
  }

  @Test
  void shouldNotTakeTheGreaterTermOfAVoteOfAnotherIncarnation() {
    // given a candidate whose vote request reaches a member that is incarnation 1 with a greater
    // term, while the configuration has incarnation 0
    final var election = startElection();
    setIncarnation(election.voter(), 1);
    context(election.voter()).setTerm(election.term() + 10);

    // when the member rejects the vote with its term
    deliverVoteResponse(election);

    // then the candidate keeps its term and stays a candidate
    assertThat(context(election.candidate()).getTerm()).isEqualTo(election.term());
    assertThat(context(election.candidate()).getRole()).isEqualTo(Role.CANDIDATE);
  }

  @Test
  void shouldTakeTheGreaterTermOfAVoteOfTheIncarnationOfTheConfiguration() {
    // given the same, with the member being the incarnation of the configuration
    final var election = startElection();
    context(election.voter()).setTerm(election.term() + 10);

    // when
    deliverVoteResponse(election);

    // then the candidate takes the term, which the test above rules out for another incarnation
    assertThat(context(election.candidate()).getTerm()).isEqualTo(election.term() + 10);
    assertThat(context(election.candidate()).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldNotTakeTheTermOfAVoteSentToAPreviousIncarnation() {
    // given a candidate whose vote request to a member is in flight when its configuration
    // replaces the member's incarnation 0 with incarnation 7
    final var election = startElection();
    replaceIncarnation(election.candidate(), election.voter(), 7);
    setIncarnation(election.voter(), 7);
    context(election.voter()).setTerm(election.term() + 10);

    // when incarnation 7 answers the request with a greater term
    deliverVoteResponse(election);

    // then the candidate keeps its term: the request did not ask incarnation 7
    assertThat(context(election.candidate()).getTerm()).isEqualTo(election.term());
  }

  @Test
  void shouldNotWinTheElectionWithTheVoteOfARemovedMember() {
    // given a candidate whose vote request to a member is in flight when a forced configuration
    // removes the member
    final var election = startElection();
    forceRemove(election.candidate(), election.voter(), election.term());

    // when the removed member grants its vote, and the remaining voter has not answered yet
    deliverVoteResponse(election);

    // then the candidate is not elected by the old voters
    assertThat(context(election.candidate()).isLeader()).isFalse();
  }

  @Test
  void shouldNotTakeTheGreaterTermOfAVoteOfARemovedMember() {
    // given a candidate whose vote request to a member is in flight when a forced configuration
    // removes the member, which is at a greater term
    final var election = startElection();
    forceRemove(election.candidate(), election.voter(), election.term());
    context(election.voter()).setTerm(election.term() + 10);

    // when it rejects the vote with its term
    deliverVoteResponse(election);

    // then the candidate keeps its term
    assertThat(context(election.candidate()).getTerm()).isEqualTo(election.term());
  }

  @Test
  void shouldNotBecomeACandidateWithThePollOfARemovedMember() {
    // given a follower whose poll request to a member is in flight when a forced configuration
    // removes the member
    final var follower = MEMBERS.get(2);
    final var removed = MEMBERS.get(1);
    // a forced configuration needs a term, which a cluster that never had a leader does not have
    MEMBERS.forEach(member -> context(member).setTerm(1));
    raft.tickElectionTimeout(follower);
    raft.runUntilDone(follower);
    forceRemove(follower, removed, context(follower).getTerm());

    // when the removed member accepts the poll, and the remaining voter has not answered yet
    deliver(removed);
    deliver(follower);

    // then the follower does not become a candidate
    assertThat(context(follower).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldNotWinTheElectionWithTheVoteOfAMemberDemotedToPassive() {
    // given a candidate whose vote request to a member is in flight when a forced configuration
    // demotes the member to passive
    final var election = startElection();
    forceConfigure(
        election.candidate(),
        election.term(),
        withType(election.candidate(), election.voter(), RaftMember.Type.PASSIVE));

    // when the demoted member grants its vote, and the remaining voter has not answered yet
    deliverVoteResponse(election);

    // then the candidate is not elected by a member that no longer votes
    assertThat(context(election.candidate()).isLeader()).isFalse();
  }

  @Test
  void shouldNotWinTheElectionWithTheMajorityOfThePreviousVoters() {
    // given a candidate whose vote request to a member is in flight when a forced configuration
    // adds a fourth voter, so that a majority needs three votes
    final var election = startElection();
    final var voters = new ArrayList<>(context(election.candidate()).getCluster().getMembers());
    voters.add(new DefaultRaftMember(MemberId.from("3"), RaftMember.Type.ACTIVE, Instant.now()));
    forceConfigure(election.candidate(), election.term(), voters);

    // when the member grants its vote, the second vote of the three that are needed now
    deliverVoteResponse(election);

    // then the candidate is not elected by the majority of the previous voters
    assertThat(context(election.candidate()).isLeader()).isFalse();
  }

  @Test
  void shouldTakeTheGreaterTermOfAVoteOfAVoterThatTheNewConfigurationKeeps() {
    // given a candidate whose vote request to a member is in flight when a forced configuration
    // adds a fourth voter, and the member, which stays the same voter, is at a greater term
    final var election = startElection();
    forceConfigure(election.candidate(), election.term(), withAFourthVoter(election.candidate()));
    context(election.voter()).setTerm(election.term() + 10);

    // when it rejects the vote with its term
    deliverVoteResponse(election);

    // then the candidate takes the term and gives up the election
    assertThat(context(election.candidate()).getTerm()).isEqualTo(election.term() + 10);
    assertThat(context(election.candidate()).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldTakeTheGreaterTermOfAPollOfAVoterThatTheNewConfigurationKeeps() {
    // given a follower whose poll request to a member is in flight when a forced configuration
    // adds a fourth voter, and the member, which stays the same voter, is at a greater term
    final var follower = MEMBERS.get(2);
    final var voter = MEMBERS.get(1);
    MEMBERS.forEach(member -> context(member).setTerm(1));
    raft.tickElectionTimeout(follower);
    raft.runUntilDone(follower);
    forceConfigure(follower, 1, withAFourthVoter(follower));
    context(voter).setTerm(11);

    // when it answers the poll with its term
    deliver(voter);
    deliver(follower);

    // then the follower takes the term, so that it no longer follows a leader of term 1
    assertThat(context(follower).getTerm()).isEqualTo(11);
  }

  @Test
  void shouldNotBecomeACandidateWithThePollOfAMemberThatIsBeingRemoved() {
    // given a follower whose poll request to a member is in flight when it appends a
    // configuration that removes the member, which is not committed yet
    final var follower = MEMBERS.get(2);
    final var removed = MEMBERS.get(1);
    raft.tickElectionTimeout(follower);
    raft.runUntilDone(follower);
    appendRemoval(follower, removed);

    // when the member accepts the poll, and the remaining voter has not answered yet
    deliver(removed);
    deliver(follower);

    // then the follower does not become a candidate with the poll of a member that no longer votes
    assertThat(context(follower).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldNotTakeTheConfigurationAsInstalledByAnotherIncarnation() {
    // given a leader, a follower that is incarnation 1 while the configuration has incarnation 0,
    // and a follower that is the incarnation of the configuration
    final var leader = electLeader();
    final var replaced = followers(leader).get(0);
    final var follower = followers(leader).get(1);
    setIncarnation(replaced, 1);

    // when the leader has a new configuration, which it sends to both followers
    final var current = context(leader).getCluster().getConfiguration();
    final var next =
        new Configuration(
            current.index() + 1,
            current.term(),
            Instant.now().toEpochMilli(),
            current.newMembers());
    context(leader).getCluster().configure(next);
    stepWhile(() -> memberContext(leader, follower).getConfigIndex() < next.index());

    // then only the follower of the configuration's incarnation has it
    assertThat(memberContext(leader, follower).getConfigIndex()).isEqualTo(next.index());
    assertThat(memberContext(leader, replaced).getConfigIndex()).isLessThan(next.index());
    assertThat(memberContext(leader, replaced).getFailureCount()).isPositive();
  }

  @Test
  void shouldNotTakeTheSnapshotAsInstalledByAnotherIncarnation() {
    // given a follower that missed entries that the leader compacted, to which the leader sent
    // the snapshot
    final var leader = electLeader();
    final var replaced = followers(leader).get(0);
    final long snapshotIndex = compactWithout(leader, replaced);
    raft.getServerProtocol(replaced).holdInstallRequests();
    stepWhile(() -> memberContext(leader, replaced).canInstall());

    // when the follower installs it as incarnation 1, while the configuration has incarnation 0
    setIncarnation(replaced, 1);
    raft.getServerProtocol(replaced).releaseInstallRequests();
    stepWhile(50, () -> memberContext(leader, replaced).getSnapshotIndex() < snapshotIndex);

    // then the leader does not take the snapshot as installed
    assertThat(raft.getServerProtocol(replaced).getReceivedInstallRequests()).isPositive();
    assertThat(memberContext(leader, replaced).getSnapshotIndex()).isLessThan(snapshotIndex);
    assertThat(memberContext(leader, replaced).getMatchIndex()).isLessThan(snapshotIndex);
  }

  @Test
  void shouldTakeTheSnapshotAsInstalledByTheIncarnationOfTheConfiguration() {
    // given the same, with the follower coming back as the incarnation of the configuration
    final var leader = electLeader();
    final var follower = followers(leader).get(0);
    final long snapshotIndex = compactWithout(leader, follower);

    // when
    stepWhile(() -> memberContext(leader, follower).getMatchIndex() < snapshotIndex);

    // then the leader takes it as installed, which the test above rules out for another
    // incarnation
    assertThat(raft.getServerProtocol(follower).getReceivedInstallRequests()).isPositive();
    assertThat(memberContext(leader, follower).getMatchIndex())
        .isGreaterThanOrEqualTo(snapshotIndex);
  }

  @Test
  void shouldKeepTheHigherMatchIndexWhenTheSameIncarnationRepliesOutOfOrder() {
    // given - the follower has appended the first entry but its reply is delayed
    final var leader = electLeader();
    final var follower = followers(leader).getFirst();
    deliver(follower);
    append(leader);
    raft.runUntilDone(leader);
    deliver(leader); // acknowledge any preceding heartbeat while the first append is in flight
    deliver(follower);
    assertThat(context(follower).getLog().getLastIndex())
        .isEqualTo(context(leader).getLog().getLastIndex());
    final var firstResponses = raft.holdResponses(Integer.parseInt(leader.id()));

    // when - the second acknowledgement arrives first
    append(leader);
    raft.runUntilDone(leader);
    deliver(follower);
    deliver(leader);
    final long lastIndex = context(leader).getLog().getLastIndex();
    assertThat(memberContext(leader, follower).getMatchIndex()).isEqualTo(lastIndex);
    firstResponses.run();
    raft.runUntilDone(leader);

    // then
    assertThat(memberContext(leader, follower).getMatchIndex()).isEqualTo(lastIndex);
  }

  @Test
  void shouldNotTakeAnAnswerToARequestToThePreviousIncarnationForTheNewOne() {
    // given a leader that sent an entry to a follower, which did not receive it yet
    final var leader = electLeader();
    final var replaced = followers(leader).get(0);
    append(leader);
    raft.runUntilDone(leader);
    final long lastIndex = context(leader).getLog().getLastIndex();

    // when the configuration replaces the follower by its incarnation 1 before it answers, and
    // the answer comes from incarnation 1
    replaceIncarnation(leader, replaced, 1);
    setIncarnation(replaced, 1);
    deliver(replaced);
    deliver(leader);

    // then the answer is about a request to the previous incarnation, and does not count for the
    // new one
    assertThat(memberContext(leader, replaced).getMatchIndex()).isZero();

    // and the answer to a request to the new incarnation counts
    stepWhile(() -> memberContext(leader, replaced).getMatchIndex() < lastIndex);
    assertThat(memberContext(leader, replaced).getMatchIndex()).isGreaterThanOrEqualTo(lastIndex);
  }

  @Test
  void shouldStampEveryRequestWithTheIncarnationOfTheSender() {
    // given a leader that is incarnation 5, as its configuration has it
    final var leader = electLeader();
    final var follower = followers(leader).get(0);
    replaceIncarnation(leader, leader, 5);
    setIncarnation(leader, 5);
    final var sent = raft.getServerProtocol(leader).getSentRequests();
    sent.clear();

    // when it appends, configures, sends a snapshot, and then campaigns again
    compactWithout(leader, follower);
    stepWhile(() -> raft.getServerProtocol(follower).getReceivedInstallRequests() == 0);
    context(leader).transition(Role.FOLLOWER);
    raft.tickElectionTimeout(leader);
    raft.runUntilDone(leader);
    deliverAllButTheLeader(leader);
    deliver(leader);

    // then every request carries its incarnation
    assertThat(sent)
        .extracting(request -> request.getClass().getSimpleName())
        .contains(
            "VersionedAppendRequest",
            "ConfigureRequest",
            "InstallRequest",
            "PollRequest",
            "VoteRequest");
    assertThat(sent)
        .extracting(request -> ((AbstractRaftRequest) request).incarnation())
        .containsOnly(5L);
  }

  @Test
  void shouldNotCommitOnTheAnswerOfANewIncarnation() {
    // given a leader with one follower down and one that is incarnation 1, while the configuration
    // has incarnation 0
    final var leader = electLeader();
    final var down = followers(leader).get(0);
    final var replaced = followers(leader).get(1);
    final long commitIndex = context(leader).getCommitIndex();
    setIncarnation(replaced, 1);

    // when the leader appends an entry, and the follower acknowledges it
    append(leader);
    raft.runUntilDone(leader);
    raft.getServerProtocol(down).dropAllMessages();
    deliver(replaced);
    deliver(leader);

    // then the answer arrived, but does not count for the member of the configuration
    assertThat(memberContext(leader, replaced).getFailureCount()).isPositive();
    assertThat(context(leader).getCommitIndex()).isEqualTo(commitIndex);

    // and the entry commits once the member answers as the incarnation of the configuration
    setIncarnation(replaced, 0);
    final long lastIndex = context(leader).getLog().getLastIndex();
    stepWhile(() -> context(leader).getCommitIndex() < lastIndex);
    assertThat(context(leader).getCommitIndex()).isEqualTo(lastIndex);
  }

  @Test
  void shouldNotTakeAConfigurationAnswerToThePreviousIncarnationForTheNewOne() {
    // given a leader that sent a new configuration to a follower, which did not receive it yet
    final var leader = electLeader();
    final var replaced = followers(leader).get(0);
    final long configIndex = memberContext(leader, replaced).getConfigIndex();
    final var current = context(leader).getCluster().getConfiguration();
    context(leader)
        .getCluster()
        .configure(
            new Configuration(
                current.index() + 1,
                current.term(),
                Instant.now().toEpochMilli(),
                current.newMembers()));
    raft.tickHeartbeatTimeout(leader);
    raft.runUntilDone(leader);
    assertThat(memberContext(leader, replaced).canConfigure()).isFalse();

    // when the configuration replaces the follower by its incarnation 1 before it answers, and
    // the answer comes from incarnation 1
    replaceIncarnation(leader, replaced, 1);
    setIncarnation(replaced, 1);
    deliver(replaced);
    deliver(leader);

    // then the leader does not take the configuration as the one of the new incarnation
    assertThat(memberContext(leader, replaced).getConfigIndex()).isEqualTo(configIndex);
  }

  @Test
  void shouldNotTakeASnapshotAnswerToThePreviousIncarnationForTheNewOne() {
    // given a leader that sent the snapshot to a follower, which did not receive it yet
    final var leader = electLeader();
    final var replaced = followers(leader).get(0);
    compactWithout(leader, replaced);
    raft.getServerProtocol(replaced).holdInstallRequests();
    stepWhile(() -> memberContext(leader, replaced).canInstall());

    // when the configuration replaces the follower by its incarnation 1 before it answers, and
    // the answer comes from incarnation 1
    replaceIncarnation(leader, replaced, 1);
    setIncarnation(replaced, 1);
    raft.getServerProtocol(replaced).releaseInstallRequests();
    // the follower answers once it wrote the chunk, which takes more than one round
    for (int i = 0; i < 5; i++) {
      deliver(replaced);
      deliver(leader);
    }

    // then the snapshot replication to the new incarnation starts over
    assertThat(memberContext(leader, replaced).getSnapshotIndex()).isZero();
    assertThat(memberContext(leader, replaced).canInstall()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldRejectTransferWhenTheTargetIsRemovedOrReplacedBeforeStepDown(final boolean replace) {
    // given
    final var leader = electLeader();
    final var target = followers(leader).getFirst();
    final var transfer =
        context(leader)
            .getRaftRole()
            .onTransfer(TransferRequest.builder().withMember(target).build());
    assertThat(transfer).isNotDone();

    // when - an already queued configuration change runs before the transfer callback
    if (replace) {
      replaceIncarnation(leader, target, 1);
    } else {
      appendRemoval(leader, target);
    }
    raft.runUntilDone(leader);

    // then
    assertThat(transfer).isCompleted();
    assertThat(transfer.join().status()).isEqualTo(RaftResponse.Status.ERROR);
    assertThat(transfer.join().error().type()).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(context(leader).isLeader()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldRejectATransferToAnOldVoterDuringJointConsensus(final boolean demote) {
    // given - the target is still active in the old configuration
    final var leader = electLeader();
    final var target = followers(leader).getFirst();
    final var request = TransferRequest.builder().withMember(target).build();
    final var role = context(leader).getRaftRole();
    final var pending = role.onTransfer(request);
    final var cluster = context(leader).getCluster();
    final var current = cluster.getConfiguration();
    final var updated =
        demote
            ? withType(leader, target, RaftMember.Type.PASSIVE)
            : current.newMembers().stream().filter(m -> !m.memberId().equals(target)).toList();
    cluster.configure(
        new Configuration(
            current.index() + 1,
            current.term(),
            Instant.now().toEpochMilli(),
            updated,
            current.newMembers()));
    assertThat(cluster.getMember(target).getType()).isEqualTo(RaftMember.Type.ACTIVE);

    // when - reject both at admission and at the deferred step-down
    final var late = role.onTransfer(request);
    assertThat(late).isDone();
    raft.runUntilDone(leader);

    // then
    assertThat(late.join().error().type()).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(pending.join().error().type()).isEqualTo(RaftError.Type.ILLEGAL_MEMBER_STATE);
    assertThat(context(leader).isLeader()).isTrue();
  }

  @Test
  void shouldNotTakeTheTermOfAnAnswerOfARemovedMember() {
    // given a leader that sent an entry to a follower, which did not receive it yet
    final var leader = electLeader();
    final var removed = followers(leader).get(0);
    append(leader);
    raft.runUntilDone(leader);

    // when the follower leaves, and only then answers with a greater term
    raft.leave(removed);
    raft.runUntilDone(removed);
    stepWhileSkipping(
        removed, () -> context(leader).getCluster().getMemberContext(removed) != null);
    assertThat(context(leader).getCluster().getMemberContext(removed)).isNull();
    final long term = context(leader).getTerm();
    context(removed).setTerm(term + 10);
    deliver(removed);
    deliver(leader);

    // then the leader keeps its term and its leadership
    assertThat(context(leader).getTerm()).isEqualTo(term);
    assertThat(context(leader).isLeader()).isTrue();
  }

  /**
   * Lets a member poll the others and become a candidate. Its vote requests are not delivered yet,
   * so the election waits for them.
   */
  private Election startElection() {
    final var candidate = MEMBERS.get(2);
    final var voter = MEMBERS.get(1);
    final var silent = MEMBERS.get(0);
    raft.tickElectionTimeout(candidate);
    raft.runUntilDone(candidate);
    deliver(voter);
    deliver(silent);
    deliver(candidate);
    assertThat(context(candidate).getRole()).isEqualTo(Role.CANDIDATE);
    raft.runUntilDone(candidate);
    return new Election(candidate, voter, context(candidate).getTerm());
  }

  private void deliverVoteResponse(final Election election) {
    deliver(election.voter());
    deliver(election.candidate());
  }

  private MemberId electLeader() {
    final var candidate = MEMBERS.get(2);
    raft.tickElectionTimeout(candidate);
    stepWhile(() -> !context(candidate).isLeader());
    assertThat(context(candidate).isLeader()).isTrue();
    // let the followers take the leader's first entry
    step(5);
    return candidate;
  }

  /**
   * Appends and commits entries while the member is down, and compacts the log of the leader past
   * them, so that the member needs the snapshot.
   */
  private long compactWithout(final MemberId leader, final MemberId down) {
    // enough entries to fill a segment of the log, which is what compaction deletes
    for (int i = 0; i < 400; i++) {
      append(leader);
      stepWithout(down);
    }
    final long committed = context(leader).getCommitIndex();
    raft.takeSnapshot(leader, committed);
    raft.runUntilDone(leader);
    context(leader)
        .getThreadContext()
        .execute(() -> context(leader).getLog().deleteUntil(committed));
    raft.runUntilDone(leader);
    assertThat(context(leader).getLog().getFirstIndex()).isGreaterThan(1);
    return committed;
  }

  private void append(final MemberId leader) {
    ((LeaderRole) context(leader).getRaftRole())
        .appendEntry(-1, -1, ByteBuffer.wrap(new byte[0]), new AppendResult());
  }

  private void replaceIncarnation(
      final MemberId leader, final MemberId member, final long incarnation) {
    final var current = context(leader).getCluster().getConfiguration();
    final var members =
        current.newMembers().stream()
            .map(
                m ->
                    m.memberId().equals(member)
                        ? (RaftMember)
                            new DefaultRaftMember(
                                m.memberId(), m.getType(), m.getLastUpdated(), incarnation)
                        : m)
            .toList();
    context(leader)
        .getCluster()
        .configure(
            new Configuration(
                current.index() + 1, current.term(), Instant.now().toEpochMilli(), members));
  }

  /** Lets the member take a forced configuration, in the given term, without the removed one. */
  private void forceRemove(final MemberId member, final MemberId removed, final long term) {
    final var remaining =
        context(member).getCluster().getConfiguration().newMembers().stream()
            .filter(m -> !m.memberId().equals(removed))
            .collect(Collectors.toCollection(HashSet::new));
    forceConfigure(member, term, remaining);
    assertThat(context(member).getCluster().getMemberContext(removed)).isNull();
  }

  /** Lets the member take a forced configuration, in the given term, with the given members. */
  private void forceConfigure(
      final MemberId member, final long term, final Collection<RaftMember> newMembers) {
    final var current = context(member).getCluster().getConfiguration();
    context(member)
        .getRaftRole()
        .onForceConfigure(
            ForceConfigureRequest.builder()
                .withTerm(term)
                .withIndex(current.index() + 1)
                .withTime(Instant.now().toEpochMilli())
                .withNewMembers(new HashSet<>(newMembers))
                .from(MEMBERS.get(0))
                .build())
        .join();
  }

  /** Lets the member append a configuration, which is not committed, without the removed one. */
  private void appendRemoval(final MemberId member, final MemberId removed) {
    final var current = context(member).getCluster().getConfiguration();
    final var remaining =
        current.newMembers().stream().filter(m -> !m.memberId().equals(removed)).toList();
    context(member)
        .getCluster()
        .configure(
            new Configuration(
                current.index() + 1, current.term(), Instant.now().toEpochMilli(), remaining));
  }

  /** Returns the members of the member's configuration, with the given one changed to the type. */
  private List<RaftMember> withType(
      final MemberId member, final MemberId changed, final RaftMember.Type type) {
    return context(member).getCluster().getConfiguration().newMembers().stream()
        .map(
            m ->
                m.memberId().equals(changed)
                    ? (RaftMember)
                        new DefaultRaftMember(m.memberId(), type, Instant.now(), m.incarnation())
                    : m)
        .toList();
  }

  private List<RaftMember> withAFourthVoter(final MemberId member) {
    final var voters = new ArrayList<>(context(member).getCluster().getMembers());
    voters.add(new DefaultRaftMember(MemberId.from("3"), RaftMember.Type.ACTIVE, Instant.now()));
    return voters;
  }

  private void setIncarnation(final MemberId member, final long incarnation) {
    context(member).getCluster().setLocalIncarnation(incarnation);
  }

  private List<MemberId> followers(final MemberId leader) {
    return MEMBERS.stream().filter(member -> !member.equals(leader)).toList();
  }

  private void deliver(final MemberId member) {
    raft.getServerProtocol(member).receiveAll();
    raft.runUntilDone(member);
  }

  private void step(final int steps) {
    stepWhile(steps, () -> true);
  }

  private void stepWhile(final BooleanSupplier condition) {
    stepWhile(100, condition);
  }

  /** Each step delivers the messages of every member, then ticks its heartbeat timeout. */
  private void stepWhile(final int maxSteps, final BooleanSupplier condition) {
    for (int i = 0; i < maxSteps && condition.getAsBoolean(); i++) {
      for (final var member : MEMBERS) {
        deliver(member);
        raft.tickHeartbeatTimeout(member);
        raft.runUntilDone(member);
      }
    }
  }

  /** Steps the other members, while the messages to the skipped one wait in its queue. */
  private void stepWhileSkipping(final MemberId skipped, final BooleanSupplier condition) {
    for (int i = 0; i < 100 && condition.getAsBoolean(); i++) {
      for (final var member : MEMBERS) {
        if (!member.equals(skipped)) {
          deliver(member);
          raft.tickHeartbeatTimeout(member);
          raft.runUntilDone(member);
        }
      }
    }
  }

  private void deliverAllButTheLeader(final MemberId leader) {
    followers(leader).forEach(this::deliver);
  }

  private void stepWithout(final MemberId down) {
    for (final var member : MEMBERS) {
      if (member.equals(down)) {
        raft.getServerProtocol(member).dropAllMessages();
      } else {
        deliver(member);
        raft.tickHeartbeatTimeout(member);
        raft.runUntilDone(member);
      }
    }
  }

  private RaftContext context(final MemberId member) {
    return raft.getRaftContext(member);
  }

  private RaftMemberContext memberContext(final MemberId leader, final MemberId member) {
    return context(leader).getCluster().getMemberContext(member);
  }

  private record Election(MemberId candidate, MemberId voter, long term) {}
}
