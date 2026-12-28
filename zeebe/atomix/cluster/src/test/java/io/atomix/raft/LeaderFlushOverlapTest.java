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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftException.AppendFailureException;
import io.atomix.raft.RaftException.NoLeader;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.TransferRequest;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.storage.log.CoalescedFlusher;
import io.atomix.raft.zeebe.util.TestAppender;
import io.camunda.zeebe.journal.JournalException.OutOfDiskSpace;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.jmock.lib.concurrent.DeterministicScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

// A blocking join on the Raft thread would prevent the test from ever driving the disk.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class LeaderFlushOverlapTest {
  private final DeterministicScheduler disk = new DeterministicScheduler();
  private final TestAppender client = new TestAppender();
  @TempDir private Path directory;
  private ControllableRaftContexts raft;
  private int leaderNumber;
  private RaftContext leader;
  private CoalescedFlusher flusher;

  @AfterEach
  void shutdown() throws IOException {
    raft.shutdown();
  }

  @Test
  void shouldReclaimSpaceInsideTheReplicationThresholdAndRetryInOrder() throws Exception {
    // given - two entries that cannot share a 10 KiB segment, both inside the threshold
    startCluster(1);
    final var role = (LeaderRole) leader.getRaftRole();
    for (long index = 2; index <= 3; index++) {
      role.appendEntry(index, index, ByteBuffer.allocate(6 * 1024), new TestAppender());
      raft.runUntilDone();
      flushLeader();
    }
    final long pending = append();

    // when - inject disk full on the next append while the force is still queued
    final var writer = mock(BufferWriter.class);
    when(writer.getLength()).thenThrow(new OutOfDiskSpace("disk full")).thenReturn(0);
    role.appendEntry(pending + 1, pending + 1, writer, client);
    submitWrite(pending + 2);
    // A normal snapshot updates the bound but must not overwrite the emergency request.
    raft.takeSnapshot(leader.getCluster().getLocalMember().memberId(), 3);
    raft.runUntilDone();
    assertThat(leader.getLog().getFirstIndex()).isOne();
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    assertThat(leader.getLog().getLastIndex()).isEqualTo(pending);
    assertPending(pending);

    // then - compact to the snapshot, retry both writes, and still wait for their own force
    flushLeader();
    assertThat(leader.getLog().getFirstIndex()).isEqualTo(3);
    assertThat(client.getWritten())
        .extracting(entry -> entry.getApplicationEntry().highestPosition())
        .containsExactly(pending, pending + 1, pending + 2);
    assertCommitted(pending);
    flushLeader();
    assertCommitted(pending, pending + 1, pending + 2);
  }

  @Test
  void shouldNotTransferPastADeferredWriteOrRetryItAfterStepDown() throws Exception {
    // given
    startCluster(3);
    final long pending = append();
    final var role = (LeaderRole) leader.getRaftRole();
    final var deferred = new TestAppender();
    final var writer = mock(BufferWriter.class);
    when(writer.getLength()).thenThrow(new OutOfDiskSpace("disk full")).thenReturn(0);
    role.appendEntry(pending + 1, pending + 1, writer, deferred);
    raft.runUntilDone();
    assertThat(deferred.getErrors()).isEmpty();

    // when - the transfer target cannot catch up to a write not yet in the log
    final var transfer =
        role.onTransfer(TransferRequest.builder().withMember(MemberId.from("1")).build());
    assertThat(transfer.resultNow().status()).isEqualTo(RaftResponse.Status.ERROR);
    leader.transition(Role.FOLLOWER);

    // then - stop fails the write without waiting for the force or a queued compaction callback
    assertThat(deferred.getErrors()).singleElement().isInstanceOf(NoLeader.class);
    flushLeader();
    assertThat(deferred.getErrors()).hasSize(1);
    assertThat(leader.getLog().getLastIndex()).isEqualTo(pending);
  }

  @Test
  void shouldWaitForLocalFlushEvenWhenBothFollowersAcknowledge() throws Exception {
    // given
    startCluster(3);
    final long index = append();

    // when
    replicateToFollower(1, index);
    replicateToFollower(0, index);

    // then
    assertThat(leader.getLog().getLastFlushedIndex()).isLessThan(index);
    assertPending(index);
    flushLeader();
    assertCommitted(index);
  }

  @Test
  void shouldCommitOnlyTheDurablePrefixWhenQuorumCatchesUp() throws Exception {
    // given
    startCluster(3);
    final long first = append();
    flushLeader();
    assertThat(leader.getLog().getLastFlushedIndex()).isEqualTo(first);
    assertPending(first);
    final long second = append();

    // when
    replicateToFollower(1, second);

    // then
    assertCommitted(first);
    flushLeader();
    assertCommitted(first, second);
  }

  @Test
  void shouldGroupLaterWritesUntilQuorumReachesTheEntireDurableBatch() throws Exception {
    // given - the leader forces two entries together, the follower replies separately
    startCluster(3);
    final long first = append();
    raft.runUntilDone(1);
    assertThat(raft.getRaftContext(1).getLog().getLastIndex()).isEqualTo(first);
    final var firstResponses = raft.holdResponses(leaderNumber);
    final long second = append();
    flushLeader();
    raft.runUntilDone(1);
    assertThat(raft.getRaftContext(1).getLog().getLastIndex()).isEqualTo(second);

    // when - a partial acknowledgement commits the first entry but must not start a force
    final long third = append();
    firstResponses.run();
    flushLeader();
    assertCommitted(first);
    assertThat(leader.getLog().getLastFlushedIndex()).isEqualTo(second);
    final long fourth = append();
    flushLeader();
    assertThat(leader.getLog().getLastFlushedIndex()).isEqualTo(second);

    // then - the second acknowledgement alone starts the next batch, before it replicates
    raft.runUntilDone(leaderNumber);
    flushLeader();
    assertCommitted(first, second);
    assertThat(leader.getLog().getLastFlushedIndex()).isEqualTo(fourth);
    replicateToFollower(1, fourth);
    assertCommitted(first, second, third, fourth);
  }

  @Test
  void shouldCommitInOrderWhenTheSecondAcknowledgementArrivesFirst() throws Exception {
    // given
    startCluster(3);
    final long first = append();
    raft.runUntilDone(1);
    assertThat(raft.getRaftContext(1).getLog().getLastIndex()).isEqualTo(first);
    final var firstResponses = raft.holdResponses(leaderNumber);
    final long second = append();

    // when
    replicateToFollower(1, second);
    firstResponses.run();
    raft.runUntilDone();

    // then
    assertPending(first);
    flushLeader();
    assertCommitted(first, second);
  }

  @Test
  void shouldWaitForLocalDurabilityWithASingleVoter() throws Exception {
    // given
    startCluster(1);

    // when - the second append runs after the first force but before its completion callback
    final long first = append();
    assertPending(first);
    final long second = first + 1;
    ((LeaderRole) leader.getRaftRole())
        .appendEntry(second, second, ByteBuffer.allocate(Integer.BYTES), client);
    flushLeader();

    // then - the completion must schedule the next force without a follower response
    assertCommitted(first);
    assertThat(leader.getLog().getLastIndex()).isEqualTo(second);
    flushLeader();
    assertCommitted(first, second);
  }

  @Test
  void shouldFinishTheCommittedBatchBeforeTransferringLeadership() throws Exception {
    // given - the transfer waits for the first write, but a second arrives before its reply
    startCluster(3);
    final long first = append();
    raft.runUntilDone(1);
    assertThat(raft.getRaftContext(1).getLog().getLastIndex()).isEqualTo(first);
    final var firstResponses = raft.holdResponses(leaderNumber);
    final var transfer =
        leader
            .getRaftRole()
            .onTransfer(TransferRequest.builder().withMember(MemberId.from("1")).build());
    assertThat(transfer).isNotDone();
    final long second = append();
    flushLeader();

    // when - the second acknowledgement commits both writes at once
    raft.runUntilDone(1);
    raft.runUntilDone(leaderNumber);
    firstResponses.run();
    raft.runUntilDone();

    // then
    assertThat(transfer).isCompleted();
    assertThat(transfer.join().status()).isEqualTo(RaftResponse.Status.OK);
    assertThat(leader.getRole()).isEqualTo(Role.FOLLOWER);
    assertCommitted(first, second);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldFinishTransferBeforeShutdownDiscardsTheCallback(final boolean pendingWrite)
      throws Exception {
    // given - the transfer either waits on a write or already has a step-down queued
    startCluster(3);
    if (pendingWrite) {
      append();
    }
    final var transfer =
        leader
            .getRaftRole()
            .onTransfer(TransferRequest.builder().withMember(MemberId.from("1")).build());
    assertThat(transfer).isNotDone();

    // when - do not drain the executor after stopping the leader
    leader.transition(Role.INACTIVE);

    // then
    assertThat(transfer).isCompleted();
    assertThat(transfer.resultNow().status()).isEqualTo(RaftResponse.Status.ERROR);
  }

  @Test
  void shouldSurfaceCommitFailuresWhenReplicationFinishesLast() throws Exception {
    // given - the first write is durable, and the second is still waiting for disk
    startCluster(3);
    final long first = append();
    flushLeader();
    final long second = append();
    leader.addCommitListener(
        index -> {
          if (index == first) {
            throw new IllegalStateException("injected commit listener failure");
          }
        });

    // when - the follower acknowledges both writes
    raft.runUntilDone(1);
    assertThat(raft.getRaftContext(1).getLog().getLastIndex()).isEqualTo(second);

    // then - the deterministic Raft executor reports uncaught exceptions as assertion failures
    assertThatThrownBy(() -> raft.runUntilDone(leaderNumber))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("injected commit listener failure");
  }

  @Test
  void shouldReportPendingCommitFailureBeforeShutdownDiscardsQueuedTasks() throws Exception {
    // given
    startCluster(1);
    final long index = append();

    // when - do not run any tasks queued by stop
    leader.getThreadContext().execute(() -> leader.getRaftRole().stop().join());
    raft.runNextTask(MemberId.from(String.valueOf(leaderNumber)));

    // then
    assertThat(client.getErrors())
        .singleElement()
        .isInstanceOfSatisfying(
            AppendFailureException.class, error -> assertThat(error.getIndex()).isEqualTo(index));
  }

  @Test
  void shouldDrainAdmittedWritesBeforeAppendingTheLeadersDemotion() throws Exception {
    // given - broker admission is still draining a write while the demotion is requested
    startCluster(3);
    final var frozen = installWriteBarrier();
    final var member = leader.getCluster().getLocalMember();
    final long before = leader.getLog().getLastIndex();
    member.demote(RaftMember.Type.PASSIVE);
    raft.runUntilDone();
    assertThat(leader.getLog().getLastIndex()).isEqualTo(before);

    // when - the sequencer submits its last accepted write before it reports frozen
    submitWithoutDraining(before + 1);
    frozen.complete(0L);
    raft.runUntilDone();

    // then - the joint entry follows the accepted write, even with a stalled disk
    assertThat(client.getWritten()).extracting(entry -> entry.index()).containsExactly(before + 1);
    assertThat(client.getErrors()).isEmpty();
    assertThat(leader.getCluster().getConfiguration().index()).isEqualTo(before + 2);
    assertThat(leader.getCluster().inJointConsensus()).isTrue();
  }

  @Test
  void shouldAbandonDemotionIfLeadershipEndsWhileDrainingWrites() throws Exception {
    // given
    startCluster(3);
    final var frozen = installWriteBarrier();
    final long before = leader.getLog().getLastIndex();
    final var demoting = leader.getCluster().getLocalMember().demote(RaftMember.Type.PASSIVE);
    raft.runUntilDone();

    // when
    leader.transition(Role.FOLLOWER);
    assertThat(demoting).isCompletedExceptionally();
    frozen.complete(0L);
    raft.runUntilDone();

    // then
    assertThat(leader.getLog().getLastIndex()).isEqualTo(before);
    assertThat(leader.getCluster().inJointConsensus()).isFalse();
  }

  @Test
  void shouldNotStartRemovalWhenTheBrokerFailsToFreezeWrites() throws Exception {
    // given
    startCluster(3);
    final var frozen = installWriteBarrier();
    final var member = leader.getCluster().getLocalMember();
    final long before = leader.getLog().getLastIndex();
    final var demoting = member.demote(RaftMember.Type.PASSIVE);
    raft.runUntilDone();

    // when
    frozen.completeExceptionally(new IllegalStateException("could not pause processing"));
    raft.runUntilDone();

    // then
    assertThat(demoting).isCompletedExceptionally();
    assertThat(leader.getCluster().inJointConsensus()).isFalse();
    assertThat(append()).isEqualTo(before + 1);
  }

  private CompletableFuture<Long> installWriteBarrier() {
    final var barrier = mock(LeadershipTransferWriteBarrier.class);
    final var frozen = new CompletableFuture<Long>();
    when(barrier.freeze(leader.getConfigurationChangeTimeout())).thenReturn(frozen);
    leader.setLeadershipTransferWriteBarrier(barrier);
    return frozen;
  }

  @Test
  void shouldCommitJointConfigurationWhileTheNextMetadataWriteIsBlocked() throws Exception {
    // given - the joint entry has a quorum, and a write queues ahead of its flush callback
    startCluster(3);
    raft.leave(MemberId.from("0"));
    raft.runUntilDone();
    raft.runUntilDone(leaderNumber);
    final long joint = leader.getLog().getLastIndex();
    assertThat(leader.getCluster().inJointConsensus()).isTrue();
    raft.runUntilDone(1);
    raft.runUntilDone(leaderNumber);
    replicateToFollower(1, joint);
    submitWithoutDraining(joint + 1);
    disk.runUntilIdle();
    assertThat(leader.getLog().getLastFlushedIndex()).isEqualTo(joint);
    assertPending(joint);

    // when - hold the monitor that storeLastFlushedIndex holds across the next .meta write
    final var meta = leader.getMetaStore();
    try (final var executor = Executors.newSingleThreadExecutor()) {
      synchronized (meta) {
        final var commit = CompletableFuture.runAsync(raft::runUntilDone, executor);
        assertThat(commit).succeedsWithin(Duration.ofSeconds(5));
      }
    }

    // then - the joint configuration is on disk, but the later write is not durable yet
    assertThat(meta.loadConfiguration().index()).isEqualTo(joint);
    assertThat(meta.commitIndex()).isEqualTo(joint);
    assertThat(meta.loadLastFlushedIndex()).isEqualTo(joint);
    assertThat(client.getWritten()).extracting(entry -> entry.index()).containsExactly(joint + 1);
    assertThat(disk.isIdle()).isFalse();
    assertPending(joint + 1);
  }

  @Test
  void shouldNotStartAWritableBrokerWhenRecoveringTheLeadersOwnRemoval() throws Exception {
    // given - the old voter can still win an election under its joint configuration
    startCluster(1);
    raft.leave(leader.getCluster().getLocalMember().memberId());
    raft.runUntilDone();
    raft.runUntilDone(leaderNumber);
    assertThat(leader.getCluster().inJointConsensus()).isTrue();
    leader.transition(Role.FOLLOWER);
    final var roles = new ArrayList<Role>();
    leader.addRoleChangeListener((role, term) -> roles.add(role));
    raft.runUntilDone();

    // when - the new leader's no-op commits, but the final removal still waits for disk
    leader.setTerm(leader.getTerm() + 1);
    leader.transition(Role.LEADER);
    flushLeader();

    // then - the broker must never install a writable sequencer for this temporary leader
    assertThat(leader.getCluster().getConfiguration().allMembers()).isEmpty();
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    assertThat(roles).doesNotContain(Role.LEADER);
    flushLeader();
    assertThat(roles).endsWith(Role.INACTIVE);
  }

  @Test
  void shouldFlushTheFinalConfigurationWithoutWaitingForTheRemovedVoter() throws Exception {
    // given - the last remote voter receives just the joint entry
    startCluster(2);
    raft.leave(MemberId.from("1"));
    raft.runUntilDone();
    raft.runUntilDone(leaderNumber);
    assertThat(leader.getCluster().inJointConsensus()).isTrue();
    final long joint = leader.getLog().getLastIndex();
    raft.runUntilDone(1);
    raft.runUntilDone(leaderNumber);
    raft.runUntilDone(1);
    assertThat(raft.getRaftContext(1).getLog().getLastIndex()).isEqualTo(joint);

    // when - the local force also covers a later write before the joint entry commits
    final long write = append();
    flushLeader();
    assertPending(joint);
    raft.runUntilDone(leaderNumber);
    assertThat(leader.getCommitIndex()).isEqualTo(joint);
    assertThat(leader.getCluster().isSingleMemberCluster()).isTrue();
    final long removal = leader.getLog().getLastIndex();
    assertThat(removal).isEqualTo(write + 1);

    // then - no more messages are needed to commit both the write and the final configuration
    flushLeader();
    assertThat(leader.getCommitIndex()).isEqualTo(removal);
    assertThat(client.getCommitted()).containsExactly(write);
  }

  @Test
  void shouldNotAcceptWritesWhileTheLastVoterIsLeaving() throws Exception {
    // given - the joint configuration has committed; the final removal still needs a force
    startCluster(1);
    final var leaving = raft.leave(leader.getCluster().getLocalMember().memberId());
    raft.runUntilDone();
    raft.runUntilDone(leaderNumber);
    flushLeader();
    final long removal = leader.getLog().getLastIndex();
    assertThat(leader.getCluster().getConfiguration().allMembers()).isEmpty();
    assertPending(removal);
    assertThat(leaving).isNotDone();

    // when
    assertWriteRejected(removal);
    flushLeader();
    raft.runUntilDone(leaderNumber);

    // then
    assertThat(leaving).isCompleted();
    assertThat(leader.getRole()).isEqualTo(Role.INACTIVE);
    assertThat(leader.getLog().getLastIndex()).isEqualTo(removal);
    assertThat(leader.getCommitIndex()).isEqualTo(removal);
    assertThat(client.getCommitted()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = RaftMember.Type.class,
      names = {"PASSIVE", "PROMOTABLE"})
  void shouldRejectWritesBehindDemotionWhileLocalFlushIsPending(final RaftMember.Type type)
      throws Exception {
    // given - the old and new voter sets both acknowledge the joint configuration
    startCluster(3);
    final var member = leader.getCluster().getLocalMember();
    final var demoting = member.demote(type);
    raft.runUntilDone();
    final long joint = leader.getLog().getLastIndex();
    assertWriteRejected(joint);
    replicateConfiguration(joint);
    flushLeader();
    assertThat(leader.getCommitIndex()).isEqualTo(joint);
    assertThat(member.getType()).isEqualTo(type);
    final long demotion = leader.getLog().getLastIndex();
    replicateConfiguration(demotion);
    assertPending(demotion);
    assertThat(demoting).isNotDone();

    // when - the new voters have accepted the demotion but the old leader is still running
    assertWriteRejected(demotion);
    flushLeader();

    // then
    assertThat(demoting).isCompleted();
    assertThat(leader.getRole()).isEqualTo(Role.valueOf(type.name()));
    assertThat(leader.getCommitIndex()).isEqualTo(demotion);
    assertThat(client.getCommitted()).isEmpty();
  }

  @Test
  void shouldAllowAHealthyVoterToCommitWhileTheHighestPriorityDiskRemainsStalled()
      throws Exception {
    // given - the highest priority member times out waiting for its disk
    startCluster(3);
    final long index = append();
    replicateToFollower(1, index);
    replicateToFollower(0, index);
    leader.stepDownUntilFlushed(leader.getLog().flush(index));
    assertThat(leader.isCampaigningDisallowed()).isTrue();

    // when - only the other disks make progress
    for (int i = 0; i < 200 && raft.getRaftContext(1).getCommitIndex() <= index; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
      assertThat(leader.getRole()).isEqualTo(Role.FOLLOWER);
    }

    // then - the next leader committed its no-op, including the previous term's entry
    assertThat(raft.getRaftContext(1).getCommitIndex()).isGreaterThan(index);
    assertThat(leader.getLog().getLastFlushedIndex()).isLessThan(index);
    flushLeader();
    assertThat(leader.isCampaigningDisallowed()).isFalse();
  }

  @Test
  void shouldStepDownIfLocalFlushFailsAfterQuorum() throws Exception {
    // given
    startCluster(3);
    final long index = append();
    replicateToFollower(1, index);
    assertPending(index);

    // when - closing the flusher fails the pending force without stopping the leader
    flusher.close();
    raft.runUntilDone();

    // then
    assertThat(leader.getLog().getLastFlushedIndex()).isLessThan(index);
    assertCommitFailed(index);
  }

  @Test
  void shouldIgnoreFlushAfterSteppingDownWithAQuorum() throws Exception {
    // given
    startCluster(3);
    final long index = append();
    replicateToFollower(1, index);

    // when
    leader.getThreadContext().execute(() -> leader.transition(Role.FOLLOWER));
    raft.runUntilDone();
    assertCommitFailed(index);
    flushLeader();

    // then
    assertThat(leader.getLog().getLastFlushedIndex()).isEqualTo(index);
    assertCommitFailed(index);
  }

  private void startCluster(final int voters) throws Exception {
    raft = new ControllableRaftContexts(voters, cfg -> cfg.setMaxAppendsPerFollower(6));
    // In a pair, member 0's bootstrap election wins before the priority election.
    leaderNumber = voters == 2 ? 0 : voters - 1;
    final var leaderId = MemberId.from(String.valueOf(leaderNumber));
    flusher = new CoalescedFlusher(new DeterministicSingleThreadContext(disk, leaderId));
    raft.setFlusherFactory(leaderId, ignored -> flusher);
    raft.setup(directory, new Random(1));
    leader = raft.getRaftContext(leaderId);
    raft.tickElectionTimeout(leaderId);
    for (int i = 0; i < 100 && !raft.allMembersAreReady(); i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
      flushLeader();
    }
    assertThat(leader.getRole()).isEqualTo(Role.LEADER);
    raft.assertAllMembersAreReady();
    // Deliver the outstanding bootstrap round before sending client appends.
    raft.processAllMessage();
    raft.runUntilDone();
    raft.runUntilDone(leaderNumber);
  }

  private long append() {
    final long index = leader.getLog().getLastIndex() + 1;
    submitWrite(index);
    assertThat(leader.getLog().getLastIndex()).isEqualTo(index);
    return index;
  }

  private void assertWriteRejected(final long lastIndex) {
    submitWrite(lastIndex + 1);
    // Reject before writing, not by truncating the entry when we step down.
    assertThat(client.getWritten()).isEmpty();
    assertThat(client.getErrors()).hasSize(1);
    assertThat(client.pollError()).isInstanceOf(NoLeader.class);
    assertThat(leader.getLog().getLastIndex()).isEqualTo(lastIndex);
  }

  private void submitWrite(final long position) {
    submitWithoutDraining(position);
    raft.runUntilDone();
  }

  private void submitWithoutDraining(final long position) {
    ((LeaderRole) leader.getRaftRole())
        .appendEntry(position, position, ByteBuffer.allocate(Integer.BYTES), client);
  }

  private void replicateConfiguration(final long index) {
    // Each follower receives a configure request before the append carrying the entry.
    raft.runUntilDone(0);
    raft.runUntilDone(1);
    raft.runUntilDone(leaderNumber);
    replicateToFollower(1, index);
    replicateToFollower(0, index);
  }

  private void replicateToFollower(final int follower, final long index) {
    raft.runUntilDone(follower);
    raft.runUntilDone(leaderNumber);
    final var member =
        leader.getCluster().getMemberContext(MemberId.from(String.valueOf(follower)));
    assertThat(member.getMatchIndex()).isEqualTo(index);
  }

  private void flushLeader() {
    disk.runUntilIdle();
    raft.runUntilDone();
  }

  private void assertPending(final long index) {
    assertThat(leader.getCommitIndex()).isLessThan(index);
    assertThat(client.getCommitted()).isEmpty();
    assertThat(client.getErrors()).isEmpty();
  }

  private void assertCommitted(final Long... indexes) {
    assertThat(leader.getCommitIndex()).isEqualTo(indexes[indexes.length - 1]);
    assertThat(client.getCommitted()).containsExactly(indexes);
    assertThat(client.getErrors()).isEmpty();
  }

  private void assertCommitFailed(final long index) {
    assertThat(leader.getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(leader.getCommitIndex()).isLessThan(index);
    assertThat(client.getCommitted()).isEmpty();
    assertThat(client.getErrors())
        .singleElement()
        .isInstanceOfSatisfying(
            AppendFailureException.class, error -> assertThat(error.getIndex()).isEqualTo(index));
  }
}
