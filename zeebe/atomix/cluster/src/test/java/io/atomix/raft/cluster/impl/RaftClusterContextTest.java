/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.cluster.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.JoinResponse;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.RaftServerProtocol;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.log.RaftLogUncommittedReader;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.storage.system.MetaStore;
import io.atomix.utils.concurrent.Scheduled;
import io.atomix.utils.concurrent.ThreadContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class RaftClusterContextTest {

  @Test
  void shouldConfigureFromStored() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var configuration = new Configuration(1, 1, Instant.now().toEpochMilli(), members);
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap().join();

    // then
    assertThat(context.getLocalMember().memberId()).isEqualTo(MemberId.from("1"));
    assertThat(context.inJointConsensus()).isFalse();
    assertThat(context.getMembers()).containsAll(members);
    assertThat(context.isSingleMemberCluster()).isFalse();
    assertThat(context.getVotingMembers()).containsAll(remoteMembers);
    assertThat(
            context.getReplicationTargets().stream()
                .map(RaftMemberContext::getMember)
                .map(RaftMember.class::cast))
        .containsAll(remoteMembers);
    assertThat(members)
        .allMatch(member -> context.isMember(member.memberId()))
        .allSatisfy(member -> assertThat(context.getMember(member.memberId())).isNotNull());
    assertThat(remoteMembers)
        .allSatisfy(member -> assertThat(context.getMemberContext(member.memberId())).isNotNull());
  }

  @Test
  void shouldReconfigureOverStored() {
    // given -- stored configuration that only contains the local member
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), List.of(localMember)));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when -- reconfigure with a new configuration that contains all members
    context.configure(new Configuration(2, 1, Instant.now().toEpochMilli(), members));

    // then -- new configuration is used
    assertThat(context.getLocalMember().memberId()).isEqualTo(MemberId.from("1"));
    assertThat(context.inJointConsensus()).isFalse();
    assertThat(context.getMembers()).containsAll(members);
    assertThat(context.isSingleMemberCluster()).isFalse();
    assertThat(context.getVotingMembers()).containsAll(remoteMembers);
    assertThat(
            context.getReplicationTargets().stream()
                .map(RaftMemberContext::getMember)
                .map(RaftMember.class::cast))
        .containsAll(remoteMembers);
    assertThat(members)
        .allMatch(member -> context.isMember(member.memberId()))
        .allSatisfy(member -> assertThat(context.getMember(member.memberId())).isNotNull());
    assertThat(remoteMembers)
        .allSatisfy(member -> assertThat(context.getMemberContext(member.memberId())).isNotNull());
  }

  @Test
  void shouldKeepRemovedMembersAsReplicationTargetsUntilCommit() {
    // given -- stored configuration that contains all members
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, Instant.now().toEpochMilli(), members));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when -- an uncommitted configuration is appended that drops both remote members (the mock
    // RaftContext's commit index stays at its default of 0, below the new configuration's index)
    context.configure(new Configuration(2, 1, Instant.now().toEpochMilli(), List.of(localMember)));

    // then -- append-time membership bookkeeping already reflects the new configuration
    assertThat(context.getLocalMember().memberId()).isEqualTo(MemberId.from("1"));
    assertThat(context.getMembers()).containsExactly(localMember);
    assertThat(context.isSingleMemberCluster()).isTrue();
    assertThat(context.getVotingMembers()).isEmpty();
    assertThat(remoteMembers).noneMatch(member -> context.isMember(member.memberId()));

    // but -- the removed members are kept alive as replication targets until the removal commits
    assertThat(
            context.getReplicationTargets().stream()
                .map(RaftMemberContext::getMember)
                .map(RaftMember.class::cast))
        .containsExactlyInAnyOrderElementsOf(remoteMembers);
    assertThat(remoteMembers)
        .allSatisfy(member -> assertThat(context.getMemberContext(member.memberId())).isNotNull());
  }

  @Test
  void shouldRemoveContextsWhenConfigurationCommits() {
    // given -- an uncommitted configuration that drops both remote members
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, Instant.now().toEpochMilli(), members));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();
    context.configure(new Configuration(2, 1, Instant.now().toEpochMilli(), List.of(localMember)));

    // when -- the configuration commits
    context.commitCurrentConfiguration();

    // then -- the removed members' contexts are finally closed and removed
    assertThat(context.getReplicationTargets()).isEmpty();
    assertThat(remoteMembers)
        .noneMatch(member -> context.isMember(member.memberId()))
        .allSatisfy(member -> assertThat(context.getMember(member.memberId())).isNull())
        .allSatisfy(member -> assertThat(context.getMemberContext(member.memberId())).isNull());
  }

  @Test
  void shouldRemoveContextsImmediatelyOnForcedConfiguration() {
    // given -- stored configuration that contains all members
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, Instant.now().toEpochMilli(), members));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when -- a forced configuration drops both remote members, without ever committing
    context.configure(
        new Configuration(
            2, 1, Instant.now().toEpochMilli(), List.of(localMember), List.of(), true));

    // then -- the removed members' contexts are pruned immediately, at apply time
    assertThat(context.getReplicationTargets()).isEmpty();
    assertThat(remoteMembers)
        .noneMatch(member -> context.isMember(member.memberId()))
        .allSatisfy(member -> assertThat(context.getMember(member.memberId())).isNull())
        .allSatisfy(member -> assertThat(context.getMemberContext(member.memberId())).isNull());
  }

  @Test
  void shouldUpdateMemberType() {
    // given -- stored configuration that contains all members
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var oldMembers =
        Stream.concat(Stream.of(localMember), oldRemoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when -- reconfigure with a new configuration only contains the local member
    final var newLocalMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var newRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.PASSIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.PASSIVE, Instant.now()));
    final var newMembers =
        Stream.concat(Stream.of(newLocalMember), newRemoteMembers.stream()).toList();

    context.configure(new Configuration(2, 1, Instant.now().toEpochMilli(), newMembers, List.of()));

    // then -- new configuration is used
    assertThat(context.getLocalMember().memberId()).isEqualTo(MemberId.from("1"));
    assertThat(context.getLocalMember().getType()).isEqualTo(Type.ACTIVE);
    assertThat(context.isSingleMemberCluster()).isTrue();
    assertThat(context.getMembers()).containsExactlyInAnyOrderElementsOf(newMembers);
    assertThat(newRemoteMembers)
        .allMatch(member -> context.isMember(member.memberId()))
        .allSatisfy(
            member ->
                assertThat(context.getMember(member.memberId()).getType()).isEqualTo(Type.PASSIVE));
  }

  @Test
  void shouldCountVoteFromLocalMember() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, Instant.now().toEpochMilli(), members));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    final Consumer<Boolean> callback = mock();
    final var quorum = context.getVoteQuorum(callback);

    quorum.succeed(new MemberId("2"), 0);

    // then
    verify(callback).accept(true);
  }

  @Test
  void shouldRequireJointConsensusVotes() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var oldMembers =
        Stream.concat(Stream.of(localMember), oldRemoteMembers.stream()).toList();
    final var newRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, Instant.now()));
    final var newMembers =
        Stream.concat(Stream.of(localMember), newRemoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), newMembers, oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    final Consumer<Boolean> callback = mock();
    final var quorum = context.getVoteQuorum(callback);

    // then
    quorum.succeed(new MemberId("4"), 0);
    verifyNoInteractions(callback);

    quorum.succeed(new MemberId("2"), 0);
    verify(callback).accept(true);
  }

  @ParameterizedTest
  @EnumSource(value = Type.class, names = "ACTIVE", mode = EnumSource.Mode.EXCLUDE)
  void shouldIgnoreVoteFromNonActiveMember(final Type nonActiveMemberType) {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var activeMember = new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var nonActiveMember =
        new DefaultRaftMember(new MemberId("3"), nonActiveMemberType, Instant.now());
    final var configuration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(localMember, activeMember, nonActiveMember));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    final Consumer<Boolean> callback = mock();
    final var quorum = context.getVoteQuorum(callback);
    quorum.succeed(nonActiveMember.memberId(), nonActiveMember.incarnation());

    // then
    verifyNoInteractions(callback);

    quorum.succeed(activeMember.memberId(), activeMember.incarnation());
    verify(callback).accept(true);
  }

  @Test
  void shouldNotCountVoteFromNonActiveLocalMember() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.PASSIVE, Instant.now());
    final var activeMember1 = new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var activeMember2 = new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now());
    final var configuration =
        new Configuration(
            1, 1, Instant.now().toEpochMilli(), List.of(localMember, activeMember1, activeMember2));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    final Consumer<Boolean> callback = mock();
    final var quorum = context.getVoteQuorum(callback);
    quorum.succeed(activeMember1.memberId(), activeMember1.incarnation());

    // then
    verifyNoInteractions(callback);

    quorum.succeed(activeMember2.memberId(), activeMember2.incarnation());
    verify(callback).accept(true);
  }

  @Test
  void shouldIgnoreVotesFromNonActiveMembersInJointConsensus() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldActiveMember =
        new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var oldPassiveMember =
        new DefaultRaftMember(new MemberId("3"), Type.PASSIVE, Instant.now());
    final var newActiveMember =
        new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, Instant.now());
    final var newPromotableMember =
        new DefaultRaftMember(new MemberId("5"), Type.PROMOTABLE, Instant.now());
    final var configuration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(localMember, newActiveMember, newPromotableMember),
            List.of(localMember, oldActiveMember, oldPassiveMember));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    final Consumer<Boolean> callback = mock();
    final var quorum = context.getVoteQuorum(callback);
    quorum.succeed(oldPassiveMember.memberId(), oldPassiveMember.incarnation());
    quorum.succeed(newPromotableMember.memberId(), newPromotableMember.incarnation());

    // then
    verifyNoInteractions(callback);

    quorum.succeed(oldActiveMember.memberId(), oldActiveMember.incarnation());
    verifyNoInteractions(callback);

    quorum.succeed(newActiveMember.memberId(), newActiveMember.incarnation());
    verify(callback).accept(true);
  }

  @Test
  void shouldCalculateQuorum() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("5"), Type.ACTIVE, Instant.now()));
    final var members = Stream.concat(Stream.of(localMember), remoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, Instant.now().toEpochMilli(), members));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(new MemberId("2")).setMatchIndex(2);
    context.getMemberContext(new MemberId("3")).setMatchIndex(3);
    context.getMemberContext(new MemberId("4")).setMatchIndex(4);
    context.getMemberContext(new MemberId("5")).setMatchIndex(5);

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(4L);
  }

  @ParameterizedTest
  @EnumSource(value = Type.class, names = "ACTIVE", mode = EnumSource.Mode.EXCLUDE)
  void shouldIgnoreNonActiveMemberWhenCalculatingQuorum(final Type nonActiveMemberType) {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var activeMember1 = new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var activeMember2 = new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now());
    final var nonActiveMember =
        new DefaultRaftMember(new MemberId("4"), nonActiveMemberType, Instant.now());
    final var configuration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(localMember, activeMember1, activeMember2, nonActiveMember));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(activeMember1.memberId()).setMatchIndex(2);
    context.getMemberContext(activeMember2.memberId()).setMatchIndex(3);
    context.getMemberContext(nonActiveMember.memberId()).setMatchIndex(5);

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(3L);
  }

  @Test
  void shouldNotCountNonActiveLocalMemberWhenCalculatingQuorum() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.PASSIVE, Instant.now());
    final var activeMember1 = new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var activeMember2 = new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now());
    final var configuration =
        new Configuration(
            1, 1, Instant.now().toEpochMilli(), List.of(localMember, activeMember1, activeMember2));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(activeMember1.memberId()).setMatchIndex(2);
    context.getMemberContext(activeMember2.memberId()).setMatchIndex(3);

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(2L);
  }

  @Test
  void shouldUseActiveMembersFromEachConfigurationWhenCalculatingJointConsensusQuorum() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldActiveMember =
        new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var newPassiveMember =
        new DefaultRaftMember(new MemberId("2"), Type.PASSIVE, Instant.now());
    final var newActiveMember =
        new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now());
    final var configuration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(localMember, newPassiveMember, newActiveMember),
            List.of(localMember, oldActiveMember));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(oldActiveMember.memberId()).setMatchIndex(5);
    context.getMemberContext(newActiveMember.memberId()).setMatchIndex(2);

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(2L);
  }

  @Test
  void shouldCountLocalMemberOnlyWhenActiveInJointConsensusConfiguration() {
    // given
    final var oldLocalMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var newLocalMember =
        new DefaultRaftMember(new MemberId("1"), Type.PASSIVE, Instant.now());
    final var oldActiveMember =
        new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var newActiveMember1 =
        new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now());
    final var newActiveMember2 =
        new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, Instant.now());
    final var configuration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(newLocalMember, newActiveMember1, newActiveMember2),
            List.of(oldLocalMember, oldActiveMember));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(oldLocalMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(oldActiveMember.memberId()).setMatchIndex(5);
    context.getMemberContext(newActiveMember1.memberId()).setMatchIndex(4);
    context.getMemberContext(newActiveMember2.memberId()).setMatchIndex(3);

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(3L);
  }

  @Test
  void shouldNotIncludeLocalMemberInQuorumWhenItIsNotPartOfNewConfiguration() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var remoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), remoteMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(new MemberId("2")).setMatchIndex(2);
    context.getMemberContext(new MemberId("3")).setMatchIndex(3);

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(2L);
  }

  @Test
  void quorumWhenNewMembersAreAhead() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var oldMembers =
        Stream.concat(Stream.of(localMember), oldRemoteMembers.stream()).toList();
    final var newRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, Instant.now()));
    final var newMembers =
        Stream.concat(Stream.of(localMember), newRemoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), newMembers, oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    for (final var member : newRemoteMembers) {
      context.getMemberContext(member.memberId()).setMatchIndex(5);
    }

    for (final var member : oldRemoteMembers) {
      context.getMemberContext(member.memberId()).setMatchIndex(2);
    }

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(2L);
  }

  @Test
  void quorumWhenOldMembersAreAhead() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var oldMembers =
        Stream.concat(Stream.of(localMember), oldRemoteMembers.stream()).toList();
    final var newRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("5"), Type.ACTIVE, Instant.now()));
    final var newMembers =
        Stream.concat(Stream.of(localMember), newRemoteMembers.stream()).toList();

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), newMembers, oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when
    for (final var member : newRemoteMembers) {
      context.getMemberContext(member.memberId()).setMatchIndex(2);
    }

    for (final var member : oldRemoteMembers) {
      context.getMemberContext(member.memberId()).setMatchIndex(5);
    }

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(2L);
  }

  @Test
  void quorumWhenClusterBecomesSingleMember() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var oldMembers =
        Stream.concat(Stream.of(localMember), oldRemoteMembers.stream()).toList();
    final var newMembers = List.<RaftMember>of(localMember);

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), newMembers, oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when

    for (final var member : oldRemoteMembers) {
      context.getMemberContext(member.memberId()).setMatchIndex(5);
    }

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(5L);
  }

  @Test
  void quorumWhenClusterWasSingleMember() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var newRemoteMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
    final var newMembers =
        Stream.concat(Stream.of(localMember), newRemoteMembers.stream()).toList();
    final var oldMembers = List.<RaftMember>of(localMember);

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), newMembers, oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when

    for (final var member : newRemoteMembers) {
      context.getMemberContext(member.memberId()).setMatchIndex(5);
    }

    // then
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(5L);
  }

  /**
   * A joint configuration that replaces the incarnation of member 2: the old members have
   * incarnation 0, the new members have incarnation 1.
   */
  private static Configuration replacementOfMember2() {
    final var time = Instant.now();
    final var oldMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time, 0),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, time));
    final var newMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time, 1),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, time));
    return new Configuration(1, 1, time.toEpochMilli(), newMembers, oldMembers);
  }

  @Test
  void shouldFollowTheIncarnationOfTheNewMembersInTheMemberContext() {
    // given
    final var raft = raftWithStoredConfiguration(replacementOfMember2());

    // when
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // then
    assertThat(context.getExpectedIncarnation(new MemberId("2"))).hasValue(1);
    assertThat(context.getExpectedIncarnation(new MemberId("3"))).hasValue(0);
    assertThat(context.getExpectedIncarnation(new MemberId("4"))).isEmpty();
  }

  @Test
  void shouldResetWhatTheContextKnowsWhenItFollowsAnotherIncarnation() {
    // given a member with incarnation 0 that matches the log up to index 7
    final var time = Instant.now();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, time));
    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, time.toEpochMilli(), members));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();
    context.getMemberContext(new MemberId("2")).setMatchIndex(7);

    // when the configuration has the member as another incarnation
    context.configure(
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(
                members.get(0),
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time, 1),
                members.get(2))));

    // then it knows nothing of the new life
    assertThat(context.getExpectedIncarnation(new MemberId("2"))).hasValue(1);
    assertThat(context.getMemberContext(new MemberId("2")).getMatchIndex()).isZero();
  }

  @Test
  void shouldConfigureTheNewIncarnationWhateverThePreviousOneHad() {
    // given a member with incarnation 0 that was configured in this term, and reported a
    // configuration with a higher index than the next one, as one that a deposed leader appended
    final var time = Instant.now();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, time));
    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, time.toEpochMilli(), members));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();
    final var member2 = context.getMemberContext(new MemberId("2"));
    member2.setConfigTerm(1);
    member2.setConfigIndex(9);

    // when the configuration has the member as another incarnation
    final var replacement =
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(
                members.get(0),
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time, 1),
                members.get(2)));
    context.configure(replacement);

    // then the leader does not take the new life as configured, so it sends it the configuration
    assertThat(member2.getConfigIndex()).isLessThan(replacement.index());
    assertThat(member2.getConfigTerm()).isLessThan(1);
  }

  @Test
  void shouldNotCountTheNewIncarnationForTheOldMemberInTheQuorum() {
    // given a joint configuration in which member 2 is replaced, and the new incarnation of
    // member 2 matches the log up to index 9, member 3 does not match anything
    final var raft = raftWithStoredConfiguration(replacementOfMember2());
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(new MemberId("2")).setMatchIndex(9);

    // then the old members have the old incarnation of member 2, so only the new members have a
    // quorum of index 9, and the joint quorum is the smaller one
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(0L);
  }

  @Test
  void shouldCountTheMemberForTheQuorumOfTheSetThatHasItsIncarnation() {
    // given the same, with the other member matching too
    final var raft = raftWithStoredConfiguration(replacementOfMember2());
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // when
    context.getMemberContext(new MemberId("2")).setMatchIndex(9);
    context.getMemberContext(new MemberId("3")).setMatchIndex(6);

    // then member 3 is in both sets, and member 2 is only in the new one
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(6L);
  }

  @Test
  void shouldNotCountTheVoteOfTheNewIncarnationForTheOldMember() {
    // given
    final var raft = raftWithStoredConfiguration(replacementOfMember2());
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();
    final Consumer<Boolean> callback = mock();
    final var quorum = context.getVoteQuorum(callback);

    // when the new incarnation of member 2 votes
    quorum.succeed(new MemberId("2"), 1);

    // then the new members have a quorum, the old ones do not, so the election is not decided
    verifyNoInteractions(callback);

    // and the vote of member 3 decides it
    quorum.succeed(new MemberId("3"), 0);
    verify(callback).accept(true);
  }

  @Test
  void shouldHaveTheIncarnationOfTheConfigurationForTheLocalMember() {
    // given a configuration in which the local member is the incarnation 4
    final var time = Instant.now();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 4),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time));

    // when
    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, time.toEpochMilli(), members));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // then the server is that incarnation, until it is given one of its own
    assertThat(context.getLocalIncarnation()).isEqualTo(4);
    context.setLocalIncarnation(5);
    assertThat(context.getLocalIncarnation()).isEqualTo(5);
    context.configure(
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 6), members.get(1))));
    assertThat(context.getLocalIncarnation()).isEqualTo(5);
  }

  @Test
  void shouldTakeTheIncarnationOfTheLocalMemberWhereverTheConfigurationListsIt() {
    // given a configuration that lists the local member, incarnation 4, after another member
    final var time = Instant.now();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 4));

    // when
    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, time.toEpochMilli(), members));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // then
    assertThat(context.getLocalIncarnation()).isEqualTo(4);
  }

  @Test
  void shouldFollowTheIncarnationOfAMemberThatOnlyTheOldMembersHave() {
    // given a member 2 with incarnation 0
    final var time = Instant.now();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, time));
    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, time.toEpochMilli(), members));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // when a joint configuration removes member 2, which the old members have as incarnation 1
    context.configure(
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(members.get(0), members.get(2)),
            List.of(
                members.get(0),
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time, 1),
                members.get(2))));

    // then the context of member 2, which it keeps until the configuration commits, follows that
    // incarnation
    assertThat(context.getExpectedIncarnation(new MemberId("2"))).hasValue(1);
  }

  @Test
  void shouldNotBeASingleMemberClusterWhenTheOnlyVoterIsAnotherIncarnationOfTheLocalMember() {
    // given a configuration whose only voter is the local member, incarnation 0
    final var time = Instant.now();
    final var raft =
        raftWithStoredConfiguration(
            new Configuration(
                1,
                1,
                time.toEpochMilli(),
                List.of(new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time))));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();
    assertThat(context.isSingleMemberCluster()).isTrue();

    // when the server is incarnation 1
    context.setLocalIncarnation(1);

    // then it cannot win an election or commit alone
    assertThat(context.isSingleMemberCluster()).isFalse();
  }

  @Test
  void shouldNotTakeTheIncarnationOfAConfigurationReceivedBeforeTheStart() {
    // given a server that stored a configuration in which it is incarnation 7
    final var time = Instant.now();
    final var raft =
        raftWithStoredConfiguration(
            new Configuration(
                1,
                1,
                time.toEpochMilli(),
                List.of(
                    new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 7),
                    new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time))));
    final var context = new RaftClusterContext(new MemberId("1"), raft);

    // when, before it starts, it receives a configuration in which it is incarnation 0
    context.configure(
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time))));
    context.bootstrap(List.of()).join();

    // then it is the incarnation of the configuration it starts with
    assertThat(context.getConfiguration().index()).isOne();
    assertThat(context.getLocalIncarnation()).isEqualTo(7);
  }

  @Test
  void shouldTakeTheIncarnationOfTheStoredConfigurationOverAnOlderOneReceivedBeforeTheStart() {
    // given a server that stored a committed configuration in which it is incarnation 7
    final var time = Instant.now();
    final var stored =
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 7),
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time)));
    final var raft = raftWithStoredConfiguration(stored);
    when(raft.getCommitIndex()).thenReturn(2L);
    final var context = new RaftClusterContext(new MemberId("1"), raft);

    // when, before it starts, it receives an older configuration in which it is incarnation 0
    context.configure(
        new Configuration(
            1,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time))));
    context.bootstrap(List.of()).join();

    // then it starts with the stored configuration and its incarnation
    assertThat(context.getConfiguration().index()).isEqualTo(2);
    assertThat(context.getLocalIncarnation()).isEqualTo(7);
  }

  @Test
  void shouldNotReplicateToAMemberThatTheStoredConfigurationRemovedAfterAnOlderOneWasReceived() {
    // given a server that stored a committed configuration without member 3
    final var stored = configuration(2, 1, active(1), active(2));
    final var raft = raftWithStoredConfiguration(stored);
    when(raft.getCommitIndex()).thenReturn(2L);
    final var context = new RaftClusterContext(new MemberId("1"), raft);

    // when, before it starts, it receives an older configuration that still has member 3
    context.configure(configuration(1, 1, active(1), active(2), active(3)));
    context.bootstrap(List.of()).join();

    // then it starts with the stored configuration, and does not replicate to member 3
    assertThat(context.getConfiguration().index()).isEqualTo(2);
    assertThat(context.getMemberContext(new MemberId("3"))).isNull();
    assertThat(context.getReplicationTargets())
        .extracting(target -> target.getMember().memberId())
        .containsExactly(new MemberId("2"));
  }

  @Test
  void shouldTakeTheIncarnationOfTheConfigurationReceivedBeforeAJoinThatChangesNothing() {
    // given a server that received, before it joins, the committed configuration that already
    // has it as incarnation 7
    final var time = Instant.now();
    final var local = new MemberId("1");
    final var peer = new MemberId("2");
    final var configuration =
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(local, Type.ACTIVE, time, 7),
                new DefaultRaftMember(peer, Type.ACTIVE, time)));
    final var raft = raftWithStoredConfiguration(configuration);
    final var context = new RaftClusterContext(local, raft);
    when(raft.getCluster()).thenReturn(context);
    when(raft.getCommitIndex()).thenReturn(2L);
    when(raft.getConfigurationChangeTimeout()).thenReturn(Duration.ofSeconds(5));
    final var protocol = mock(RaftServerProtocol.class);
    when(raft.getProtocol()).thenReturn(protocol);
    when(protocol.join(any(), any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                JoinResponse.builder().withStatus(RaftResponse.Status.OK).withIndex(2).build()));
    context.configure(configuration);

    // when the leader accepts the join without a new configuration
    context.join(Type.ACTIVE, List.of(peer)).join();

    // then the server is the incarnation of that configuration
    assertThat(context.getLocalIncarnation()).isEqualTo(7);
  }

  @Test
  void shouldTakeTheIncarnationOfTheStoredConfigurationOverAnOlderOneReceivedBeforeAJoin() {
    // given a joiner that restarts with a stored committed configuration at index 2, in which it is
    // incarnation 7. Its log does not offer the entry: the reload from the log skips committed
    // entries, which the stub of the log reader cannot do, so the stub has none.
    final var time = Instant.now();
    final var local = new MemberId("1");
    final var peer = new MemberId("2");
    final var storedMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(local, Type.ACTIVE, time, 7),
            new DefaultRaftMember(peer, Type.ACTIVE, time));
    final var stored = new Configuration(2, 1, time.toEpochMilli(), storedMembers);
    final var raft = raftWithStoredConfiguration(stored);
    final var context = new RaftClusterContext(local, raft);
    when(raft.getCluster()).thenReturn(context);
    when(raft.getCommitIndex()).thenReturn(2L);
    when(raft.getConfigurationChangeTimeout()).thenReturn(Duration.ofSeconds(5));
    final var protocol = mock(RaftServerProtocol.class);
    when(raft.getProtocol()).thenReturn(protocol);
    when(protocol.join(any(), any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                JoinResponse.builder().withStatus(RaftResponse.Status.OK).withIndex(2).build()));
    // and that received, before it joins, an older configuration in which it is incarnation 0
    context.configure(
        new Configuration(
            1,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(local, Type.ACTIVE, time),
                new DefaultRaftMember(peer, Type.ACTIVE, time))));

    // when the leader accepts the join without a new configuration
    context.join(Type.ACTIVE, List.of(peer)).join();

    // then it starts with the stored configuration and its incarnation
    assertThat(context.getConfiguration().index()).isEqualTo(2);
    assertThat(context.getLocalIncarnation()).isEqualTo(7);
  }

  @Test
  void shouldTakeTheIncarnationOfTheLoggedConfigurationOverAnOlderOneReceivedBeforeAJoin() {
    // given a server whose log has, at index 2, a configuration in which it is incarnation 7
    final var time = Instant.now();
    final var local = new MemberId("1");
    final var peer = new MemberId("2");
    final var logged =
        entry(
            List.of(
                new DefaultRaftMember(local, Type.ACTIVE, time, 7),
                new DefaultRaftMember(peer, Type.ACTIVE, time)),
            List.of());
    final var raft = raftWithStoredConfiguration(null, logEntry(2, 1, logged));
    final var context = new RaftClusterContext(local, raft);
    when(raft.getCluster()).thenReturn(context);
    when(raft.getCommitIndex()).thenReturn(1L);
    when(raft.getConfigurationChangeTimeout()).thenReturn(Duration.ofSeconds(5));
    final var protocol = mock(RaftServerProtocol.class);
    when(raft.getProtocol()).thenReturn(protocol);
    when(protocol.join(any(), any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                JoinResponse.builder().withStatus(RaftResponse.Status.OK).withIndex(1).build()));
    // and that received, before it joins, an older configuration in which it is incarnation 0
    context.configure(
        new Configuration(
            1,
            1,
            time.toEpochMilli(),
            List.of(
                new DefaultRaftMember(local, Type.ACTIVE, time),
                new DefaultRaftMember(peer, Type.ACTIVE, time))));

    // when
    context.join(Type.ACTIVE, List.of(peer)).join();

    // then it is the incarnation of the newest configuration it has
    assertThat(context.getConfiguration().index()).isEqualTo(2);
    assertThat(context.getLocalIncarnation()).isEqualTo(7);
  }

  @Test
  void shouldKeepTheIncarnationOfTheLocalMemberWhenAConfigurationReplacesIt() {
    // given a server that is the incarnation 0 of member 1
    final var time = Instant.now();
    final var members =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time));
    final var raft =
        raftWithStoredConfiguration(new Configuration(1, 1, time.toEpochMilli(), members));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();

    // when a configuration replaces member 1 by its incarnation 1
    context.configure(
        new Configuration(
            2,
            1,
            time.toEpochMilli(),
            List.of(new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 1), members.get(1)),
            members));

    // then the server stays the life that it is, which the configuration replaces
    assertThat(context.getLocalIncarnation()).isZero();
  }

  @Test
  void shouldNotCountTheLocalMemberForTheSetThatHasAnotherIncarnationOfIt() {
    // given a joint configuration of 4 members that replaces the local member 1 by its
    // incarnation 1, and members 2 and 3 match the log up to index 9, member 4 up to index 4
    final var time = Instant.now();
    final var oldMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, time),
            new DefaultRaftMember(new MemberId("4"), Type.ACTIVE, time));
    final var newMembers =
        List.<RaftMember>of(
            new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, time, 1),
            oldMembers.get(1),
            oldMembers.get(2),
            oldMembers.get(3));
    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, time.toEpochMilli(), oldMembers, List.of()));
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();
    context.configure(new Configuration(2, 1, time.toEpochMilli(), newMembers, oldMembers));

    // when
    context.getMemberContext(new MemberId("2")).setMatchIndex(9);
    context.getMemberContext(new MemberId("3")).setMatchIndex(9);
    context.getMemberContext(new MemberId("4")).setMatchIndex(4);

    // then the old members have a quorum of index 9 with the local member, but the new members
    // count it as not reached, a member of the 4, so they need all the remote members
    assertThat(context.getQuorumFor(RaftMemberContext::getMatchIndex)).hasValue(4L);
  }

  @Test
  void demotedMemberIsNotVoting() {
    // given
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());

    final var initialConfiguration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(
                localMember,
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
                new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now())));
    final var raft = raftWithStoredConfiguration(initialConfiguration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when -- demote member 3 to passive
    final var newConfiguration =
        new Configuration(
            2,
            1,
            Instant.now().toEpochMilli(),
            List.of(
                localMember,
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
                new DefaultRaftMember(new MemberId("3"), Type.PASSIVE, Instant.now())),
            List.of());
    context.configure(newConfiguration);

    // then -- member 3 is no longer a voting member
    assertThat(context.getVotingMembers())
        .containsExactly(new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()));
  }

  @ParameterizedTest
  @EnumSource(value = Type.class, names = "ACTIVE", mode = EnumSource.Mode.EXCLUDE)
  void shouldTreatMembersActiveInEitherConfigurationAsVotingInJointConsensus(
      final Type nonActiveType) {
    // given -- a joint consensus configuration where member 2 is only active in the old
    // configuration, member 3 is only active in the new configuration and member 4 is not active
    // in either configuration
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var oldMembers =
        List.<RaftMember>of(
            localMember,
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), nonActiveType, Instant.now()),
            new DefaultRaftMember(new MemberId("4"), nonActiveType, Instant.now()));
    final var newMembers =
        List.<RaftMember>of(
            localMember,
            new DefaultRaftMember(new MemberId("2"), nonActiveType, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("4"), nonActiveType, Instant.now()));

    final var raft =
        raftWithStoredConfiguration(
            new Configuration(1, 1, Instant.now().toEpochMilli(), newMembers, oldMembers));
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // then -- members that are active in either the old or the new configuration are voting
    // members and receive poll and vote requests, the member that is active in neither does not
    assertThat(context.getVotingMembers())
        .map(RaftMember::memberId)
        .containsExactlyInAnyOrder(new MemberId("2"), new MemberId("3"));
  }

  @Test
  void shouldKeepMembersWithHighestType() {
    // given - three active members
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());

    final var initialConfiguration =
        new Configuration(
            1,
            1,
            Instant.now().toEpochMilli(),
            List.of(
                localMember,
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
                new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now())));
    final var raft = raftWithStoredConfiguration(initialConfiguration);
    final var context = new RaftClusterContext(localMember.memberId(), raft);
    context.bootstrap(List.of()).join();

    // when -- enter joint consensus with member 3 being passive
    final var newConfiguration =
        new Configuration(
            2,
            1,
            Instant.now().toEpochMilli(),
            List.of(
                localMember,
                new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
                new DefaultRaftMember(new MemberId("3"), Type.PASSIVE, Instant.now())),
            List.of());
    context.configure(newConfiguration);

    // then -- all members are still active
    assertThat(context.getConfiguration().allMembers())
        .containsExactlyInAnyOrder(
            localMember,
            new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(new MemberId("3"), Type.ACTIVE, Instant.now()));
  }

  @Test
  void shouldRecoverAppendedConfigurationFromLogOnBootstrap() {
    // given -- a stored configuration and a newer configuration entry in the log
    final var localMember = new DefaultRaftMember(new MemberId("1"), Type.ACTIVE, Instant.now());
    final var otherMember = new DefaultRaftMember(new MemberId("2"), Type.ACTIVE, Instant.now());
    final var storedConfiguration =
        new Configuration(1, 1, Instant.now().toEpochMilli(), List.of(localMember, otherMember));
    final var configurationEntry =
        new ConfigurationEntry(
            Instant.now().toEpochMilli(), List.of(localMember), List.of(localMember, otherMember));
    final var raft =
        raftWithStoredConfiguration(storedConfiguration, logEntry(2, 1, configurationEntry));
    final var context = new RaftClusterContext(localMember.memberId(), raft);

    // when
    context.bootstrap(List.of()).join();

    // then -- the configuration from the log entry is applied on top of the stored one
    assertThat(context.getConfiguration())
        .isEqualTo(
            new Configuration(
                2,
                1,
                configurationEntry.timestamp(),
                configurationEntry.newMembers(),
                configurationEntry.oldMembers(),
                false));
  }

  @Test
  void shouldKeepStoredConfigurationOverOlderConfigurationEntryOnBootstrap() {
    // given
    final var restored = configuration(3, 1, active(1), active(2), active(3));
    final var backedUp = entry(List.of(active(1), active(2), active(4)), List.of());
    final var raft = raftWithStoredConfiguration(restored, logEntry(2, 1, backedUp));

    // when
    final var context = bootstrap(raft);

    // then
    assertThat(context.getConfiguration()).isEqualTo(restored);
    assertThat(context.getMemberContext(MemberId.from("4"))).isNull();
  }

  @Test
  void shouldUseTermZeroForInitialConfigurationWithWrongStoredTerm() {
    // given
    final var raft =
        raftWithStoredConfiguration(configuration(0, 5, active(1), active(2), active(3)));

    // when
    final var context = bootstrap(raft);

    // then
    assertThat(context.getConfigurationTerm()).isZero();
  }

  @Test
  void shouldFallBackToStoredTermWhenConfigurationEntryIsMissing() {
    // given
    final var raft =
        raftWithStoredConfiguration(configuration(2, 5, active(1), active(2), active(3)));

    // when
    final var context = bootstrap(raft);

    // then
    assertThat(context.getConfigurationTerm()).isEqualTo(5);
  }

  @Test
  void shouldRollBackToStoredConfigurationAndPruneMembersWhenConfigurationEntryIsTruncated() {
    // given -- a committed stored configuration and an uncommitted one that adds member 4
    final var stored = configuration(1, 1, active(1), active(2));
    final var raft = raftWithStoredConfiguration(stored);
    when(raft.getCommitIndex()).thenReturn(1L);
    final var context = bootstrap(raft);
    context.configure(configuration(2, 2, active(1), active(2), active(4)));

    // when -- the log entry of the uncommitted configuration is truncated
    context.dropConfigurationsWithoutLogEntry(1);

    // then -- the stored configuration is back and the member it introduced is gone
    assertThat(context.getConfiguration()).isEqualTo(stored);
    assertThat(context.getMemberContext(MemberId.from("4"))).isNull();
    assertThat(context.getMemberContext(MemberId.from("2"))).isNotNull();
  }

  @Test
  void shouldRollBackToNewestRetainedConfigurationEntryAndPruneLaterMembers() {
    // given -- a stored configuration and two uncommitted configuration entries, the newer one adds
    // member 4
    final var retained = entry(List.of(active(1), active(2), active(3)), List.of(active(1)));
    final var truncated =
        entry(List.of(active(1), active(2), active(3), active(4)), retained.newMembers());
    final var raft =
        raftWithStoredConfiguration(
            configuration(1, 1, active(1), active(2)),
            logEntry(2, 1, retained),
            logEntry(3, 2, truncated));
    when(raft.getCommitIndex()).thenReturn(1L);
    final var context = bootstrap(raft);

    // when -- only the newer entry is truncated
    context.dropConfigurationsWithoutLogEntry(2);

    // then -- the older entry is still backed by the log and wins over the stored configuration
    assertThat(context.getConfiguration())
        .isEqualTo(
            new Configuration(
                2, 1, retained.timestamp(), retained.newMembers(), retained.oldMembers(), false));
    assertThat(context.getMemberContext(MemberId.from("4"))).isNull();
    assertThat(context.getMemberContext(MemberId.from("3"))).isNotNull();
  }

  @Test
  void shouldKeepConfigurationWhenItsEntryIsRetained() {
    // given -- an uncommitted configuration at index 2
    final var context = bootstrap(raftWithStoredConfiguration(configuration(1, 1, active(1))));
    final var uncommitted = configuration(2, 2, active(1), active(2));
    context.configure(uncommitted);

    // when -- the log is truncated after the configuration's entry
    context.dropConfigurationsWithoutLogEntry(2);

    // then
    assertThat(context.getConfiguration()).isEqualTo(uncommitted);
  }

  @Test
  void shouldApplyLocalMemberTypeWhenRollbackRevertsAPromotion() {
    // given -- the local member is passive in the stored configuration and promoted by an
    // uncommitted configuration, which takes effect at append
    final var raft =
        raftWithStoredConfiguration(configuration(1, 1, member(1, Type.PASSIVE), active(2)));
    when(raft.getCommitIndex()).thenReturn(1L);
    final var context = bootstrap(raft);
    context.configure(configuration(2, 2, active(1), active(2)));
    assertThat(context.getLocalMember().getType()).isEqualTo(Type.ACTIVE);
    clearInvocations(raft);

    // when -- the promotion's log entry is truncated
    context.dropConfigurationsWithoutLogEntry(1);

    // then -- the local member is passive again and the server follows
    assertThat(context.getLocalMember().getType()).isEqualTo(Type.PASSIVE);
    verify(raft).transition(Type.PASSIVE);
  }

  @Test
  void shouldRollBackToStoredConfigurationAfterLogResetEvenBelowTheNewFirstIndex() {
    // given -- an uncommitted configuration at index 5, below the first index of the reset log
    final var stored = configuration(1, 1, active(1), active(2));
    final var context = bootstrap(raftWithStoredConfiguration(stored));
    context.configure(configuration(5, 2, active(1), active(2), active(4)));

    // when -- the whole log is reset to install a snapshot at index 10
    context.reloadStoredConfiguration();

    // then -- the configuration of the removed entry is gone
    assertThat(context.getConfiguration()).isEqualTo(stored);
    assertThat(context.getMemberContext(MemberId.from("4"))).isNull();
  }

  @Test
  void shouldKeepStoredConfigurationAfterLogReset() {
    // given -- the current configuration is the stored one
    final var stored = configuration(1, 1, active(1));
    final var context = bootstrap(raftWithStoredConfiguration(stored));

    // when
    context.reloadStoredConfiguration();

    // then
    assertThat(context.getConfiguration()).isEqualTo(stored);
  }

  private static DefaultRaftMember member(final int id, final Type type) {
    return new DefaultRaftMember(new MemberId(String.valueOf(id)), type, Instant.now());
  }

  private static DefaultRaftMember active(final int id) {
    return member(id, Type.ACTIVE);
  }

  private static Configuration configuration(
      final long index, final long term, final RaftMember... members) {
    return new Configuration(index, term, Instant.now().toEpochMilli(), List.of(members));
  }

  private static ConfigurationEntry entry(
      final Collection<RaftMember> newMembers, final Collection<RaftMember> oldMembers) {
    return new ConfigurationEntry(Instant.now().toEpochMilli(), newMembers, oldMembers);
  }

  /** Bootstraps member 1 from the stored configuration and the log of the given context. */
  private static RaftClusterContext bootstrap(final RaftContext raft) {
    final var context = new RaftClusterContext(new MemberId("1"), raft);
    context.bootstrap(List.of()).join();
    return context;
  }

  private static IndexedRaftLogEntry logEntry(
      final long index, final long term, final ConfigurationEntry entry) {
    final var logEntry = mock(IndexedRaftLogEntry.class, withSettings().stubOnly());
    when(logEntry.index()).thenReturn(index);
    when(logEntry.term()).thenReturn(term);
    when(logEntry.entry()).thenReturn(entry);
    return logEntry;
  }

  private RaftContext raftWithStoredConfiguration(
      final Configuration configuration, final IndexedRaftLogEntry... logEntries) {
    final var threadContext =
        new ThreadContext() {
          @Override
          public Scheduled schedule(
              final long delay, final TimeUnit timeUnit, final Runnable callback) {
            throw new UnsupportedOperationException();
          }

          @Override
          public Scheduled schedule(
              final Duration initialDelay, final Duration interval, final Runnable callback) {
            throw new UnsupportedOperationException();
          }

          @Override
          public void execute(final Runnable command) {
            command.run();
          }
        };
    final var raft = mock(RaftContext.class);
    final var metaStore = mock(MetaStore.class, withSettings().stubOnly());
    final var log = mock(RaftLog.class, withSettings().stubOnly());
    when(raft.getThreadContext()).thenReturn(threadContext);
    when(metaStore.loadConfiguration()).thenReturn(configuration);
    when(raft.getMetaStore()).thenReturn(metaStore);
    when(raft.getLog()).thenReturn(log);
    when(log.openUncommittedReader())
        .thenAnswer(
            invocation -> {
              final var reader = mock(RaftLogUncommittedReader.class, withSettings().stubOnly());
              final var entries = List.of(logEntries).iterator();
              when(reader.hasNext()).thenAnswer(i -> entries.hasNext());
              when(reader.next()).thenAnswer(i -> entries.next());
              return reader;
            });
    return raft;
  }
}
