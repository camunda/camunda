/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.InstallRequest;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.snapshot.impl.SnapshotChunkImpl;
import io.atomix.raft.storage.RaftStorage;
import io.camunda.zeebe.snapshots.SnapshotChunk;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Every test asserts what the Raft paper requires. A failing test is a deviation from it. */
final class RaftPaperConformanceTest {

  private static final MemberId A = MemberId.from("0");
  private static final MemberId B = MemberId.from("1");
  private static final MemberId C = MemberId.from("2");

  @TempDir private Path directory;
  private ControllableRaftContexts raft;
  private List<MemberId> members;

  @AfterEach
  void shutdown() throws Exception {
    raft.shutdown();
  }

  /** Figure 2, All Servers: a response with a higher term makes the receiver a follower. */
  @Test
  void leaderStepsDownWhenAnInstallIsRejectedWithAHigherTerm() throws Exception {
    // given - A leads, B needs a snapshot, and C is up to date
    start(3);
    replicateTo(B, C);
    for (int i = 0; i < 150; i++) {
      raft.clientAppendOnLeader();
      raft.runUntilDone(A);
      deliver(C);
      deliver(A);
    }
    dropAll(B);
    deliver(A);
    raft.takeSnapshot(A, ctx(A).getCommitIndex());
    deliver(A);

    // C cannot reach A. It becomes a candidate with the poll of B, B votes for it in the next
    // term, and C crashes before it gets the vote.
    dropAll(A);
    final long oldTerm = ctx(A).getTerm();
    for (int i = 0; i < 20 && ctx(B).getTerm() == oldTerm; i++) {
      raft.tickElectionTimeout(C);
      dropAll(A);
      deliver(C);
      deliver(B);
      if (ctx(C).getTerm() == oldTerm) {
        deliver(C);
      }
    }
    assertThat(ctx(B).getTerm()).isGreaterThan(oldTerm);
    assertThat(ctx(A).getRole()).isEqualTo(Role.LEADER);
    dropAll(C);

    // when - A and B, a majority, can talk to each other without any loss, for longer than the
    // leader needs (in wall clock time) to notice that it has no quorum
    final var installsBefore = raft.getServerProtocol(B).getReceivedInstallRequests();
    final long end = System.currentTimeMillis() + 12_000;
    long simulated = 0;
    while (System.currentTimeMillis() < end && ctx(A).getTerm() == oldTerm) {
      raft.tickHeartbeatTimeout(A);
      raft.tickHeartbeatTimeout(B);
      dropAll(C);
      deliver(B);
      deliver(A);
      simulated++;
      Thread.sleep(1);
    }
    System.out.printf(
        "PROBE install-loop: heartbeats=%d installs=%d A=%s/t%d B=%s/t%d commitA=%d lastA=%d failures(B)=%d%n",
        simulated,
        raft.getServerProtocol(B).getReceivedInstallRequests() - installsBefore,
        ctx(A).getRole(),
        ctx(A).getTerm(),
        ctx(B).getRole(),
        ctx(B).getTerm(),
        ctx(A).getCommitIndex(),
        ctx(A).getLog().getLastIndex(),
        ctx(A).getCluster().getMemberContext(B).getFailureCount());

    // then
    assertThat(ctx(A).getTerm()).isGreaterThan(oldTerm);
  }

  /** Figure 2, All Servers: a request with a higher term makes the receiver a follower. */
  @Test
  void leaderStepsDownOnAnInstallRequestWithAHigherTerm() throws Exception {
    start(3);
    replicateTo(B, C);
    final long term = ctx(A).getTerm();

    raft.getServerProtocol(B).install(A, install(term + 1, B, 1000, "1000-1-1-1-0-0"));
    deliver(A);

    System.out.printf(
        "PROBE leader-install: %s term %d->%d leader=%s%n",
        ctx(A).getRole(), term, ctx(A).getTerm(), ctx(A).getLeader());
    assertThat(ctx(A).getTerm()).isEqualTo(term + 1);
    assertThat(ctx(A).getRole()).isEqualTo(Role.FOLLOWER);
  }

  /** Section 5.2: a candidate that hears from the leader of its term returns to follower. */
  @Test
  void candidateStepsDownOnAnInstallRequestOfItsTerm() throws Exception {
    start(3);
    replicateTo(B, C);
    ctx(C).transition(Role.CANDIDATE);
    raft.runUntilDone(C);
    assertThat(ctx(C).getRole()).isEqualTo(Role.CANDIDATE);

    raft.getServerProtocol(B).install(C, install(ctx(C).getTerm(), B, 1000, "1000-1-1-1-0-0"));
    deliver(C);

    System.out.printf(
        "PROBE candidate-install: %s leader=%s%n", ctx(C).getRole(), ctx(C).getLeader());
    assertThat(ctx(C).getRole()).isEqualTo(Role.FOLLOWER);
  }

  /**
   * Figure 2, RequestVote rule 2: votedFor is candidateId AND the candidate's log is up to date.
   */
  @Test
  void voteOfAnEarlierTermDoesNotSurviveACrashInTheNextTerm() throws Exception {
    // given - B voted for C in its term, and has entries that C does not have
    start(3);
    replicateTo(B, C);
    raft.clientAppendOnLeader();
    raft.runUntilDone(A);
    dropAll(C);
    deliver(B);
    deliver(A);
    final long committed = ctx(A).getCommitIndex();
    assertThat(ctx(B).getLog().getLastIndex()).isEqualTo(committed);
    assertThat(ctx(C).getLog().getLastIndex()).isLessThan(committed);
    final long nextTerm = ctx(B).getTerm() + 1;

    // when - B crashes in RaftContext#setTerm, after meta.storeTerm and before meta.clearVote
    raft.crash(
        B,
        data -> {
          try (final var meta =
              RaftStorage.builder(new SimpleMeterRegistry())
                  .withDirectory(data.toFile())
                  .build()
                  .openMetaStore()) {
            // the vote B cast before, for C, is still stored
            meta.storeVote(C, 0);
            meta.storeTerm(nextTerm);
          }
        });

    final var vote =
        raft.getServerProtocol(C)
            .vote(
                B,
                VoteRequest.builder()
                    .withTerm(nextTerm)
                    .withCandidate(C)
                    .withLastLogIndex(ctx(C).getLog().getLastIndex())
                    .withLastLogTerm(ctx(C).getLog().getLastEntry().term())
                    .build());
    deliver(B);
    deliver(C);

    // then
    System.out.printf("PROBE stale-vote: %s%n", vote.join());
    assertThat(vote).isCompletedWithValueMatching(response -> !response.voted());
  }

  /** Section 6 and Figure 3, Leader Completeness, when several voters are demoted at once. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void demotedVoterKeepsAcknowledgedEntriesOverACrash(final boolean crash) throws Exception {
    // given - A, B and C are voters, and C cannot be reached
    start(3);
    replicateTo(B, C);

    // when - B and C are demoted. A and B commit the joint configuration and an entry after it.
    final var voters =
        List.<RaftMember>of(
            new DefaultRaftMember(A, Type.ACTIVE, Instant.now()),
            new DefaultRaftMember(B, Type.PASSIVE, Instant.now()),
            new DefaultRaftMember(C, Type.PASSIVE, Instant.now()));
    raft.getServerProtocol(A)
        .reconfigure(
            A,
            ReconfigureRequest.builder()
                .withIndex(ctx(A).getCluster().getConfiguration().index())
                .withTerm(ctx(A).getCluster().getConfigurationTerm())
                .withMembers(voters)
                .from(A.id())
                .build());
    raft.getServerProtocol(A).receiveNextMessage();
    raft.runUntilDone(A);
    raft.clientAppendOnLeader();
    raft.runUntilDone(A);
    for (int i = 0;
        i < 50 && ctx(B).getLog().getLastIndex() < ctx(A).getLog().getLastIndex()
            || ctx(A).getCluster().inJointConsensus();
        i++) {
      dropAll(C);
      deliver(B);
      deliver(A);
      if (i % 3 == 2) {
        raft.tickHeartbeatTimeout(A);
      }
    }
    final long acknowledged = ctx(A).getCluster().getMemberContext(B).getMatchIndex();
    final long committed = ctx(A).getCommitIndex();
    final long lastB = ctx(B).getLog().getLastIndex();
    System.out.printf(
        "PROBE demote: A commit=%d last=%d; B last=%d commit=%d persistedCommit=%d config=%s%n",
        committed,
        ctx(A).getLog().getLastIndex(),
        lastB,
        ctx(B).getCommitIndex(),
        ctx(B).getMetaStore().commitIndex(),
        ctx(B).getCluster().getConfiguration());
    if (crash) {
      raft.crash(B, data -> {});
    }
    System.out.printf(
        "PROBE demote after crash: B last=%d commit=%d role=%s config=%s%n",
        ctx(B).getLog().getLastIndex(),
        ctx(B).getCommitIndex(),
        ctx(B).getRole(),
        ctx(B).getCluster().getConfiguration());

    // and A cannot be reached by B and C
    for (int i = 0; i < 40; i++) {
      raft.tickElectionTimeout(i % 2 == 0 ? B : C);
      for (int j = 0; j < 6; j++) {
        dropAll(A);
        deliver(B);
        deliver(C);
      }
    }
    System.out.printf(
        "PROBE demote end crash=%s: A=%s/t%d commit=%d, B=%s/t%d commit=%d last=%d, C=%s/t%d commit=%d last=%d%n",
        crash,
        ctx(A).getRole(),
        ctx(A).getTerm(),
        ctx(A).getCommitIndex(),
        ctx(B).getRole(),
        ctx(B).getTerm(),
        ctx(B).getCommitIndex(),
        ctx(B).getLog().getLastIndex(),
        ctx(C).getRole(),
        ctx(C).getTerm(),
        ctx(C).getCommitIndex(),
        ctx(C).getLog().getLastIndex());

    // then
    assertThat(acknowledged).isPositive();
    raft.assertAllLogsEqual();
    assertThat(ctx(B).getLog().getLastIndex()).isGreaterThanOrEqualTo(lastB);
  }

  /** Figure 2, persistent state: updated on stable storage before responding to RPCs. */
  @Test
  void followerAcknowledgesOnlyFlushedEntries() throws Exception {
    // given - B fails to flush an entry, and its rejection does not reach A in time
    start(3);
    replicateTo(B, C);
    raft.clientAppendOnLeader();
    raft.runUntilDone(A);
    dropAll(C);
    raft.failNextFlush(B);
    deliver(B);
    raft.getServerProtocol(A).dropNextMessage();
    final long entry = ctx(A).getLog().getLastIndex();
    assertThat(ctx(A).getCommitIndex()).isLessThan(entry);

    // when - the request times out, and A sends a heartbeat
    raft.tick(A, Duration.ofSeconds(5));
    for (int i = 0; i < 5 && ctx(A).getCommitIndex() < entry; i++) {
      raft.tickHeartbeatTimeout(A);
      dropAll(C);
      deliver(B);
      deliver(A);
    }

    // then
    final long acked = ctx(A).getCluster().getMemberContext(B).getMatchIndex();
    final long flushed = ctx(B).getMetaStore().loadLastFlushedIndex();
    System.out.printf(
        "PROBE unflushed-ack: acked=%d flushed(B)=%d committed(A)=%d%n",
        acked, flushed, ctx(A).getCommitIndex());
    assertThat(acked).isLessThanOrEqualTo(flushed);
  }

  /** The consequence of the acknowledgement of an entry that is not flushed. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void committedEntrySurvivesAPowerLossOfOneMember(final boolean flushFails) throws Exception {
    start(3);
    replicateTo(B, C);
    raft.clientAppendOnLeader();
    raft.runUntilDone(A);
    dropAll(C);
    if (flushFails) {
      raft.failNextFlush(B);
    }
    deliver(B);
    raft.getServerProtocol(A).dropNextMessage();
    final long entry = ctx(A).getLog().getLastIndex();
    raft.tick(A, Duration.ofSeconds(5));
    for (int i = 0; i < 5 && ctx(A).getCommitIndex() < entry; i++) {
      raft.tickHeartbeatTimeout(A);
      dropAll(C);
      deliver(B);
      deliver(A);
    }
    assertThat(ctx(A).getCommitIndex()).isEqualTo(entry);

    // when - B loses power, which loses what was not flushed, and A cannot be reached
    final long flushed = ctx(B).getMetaStore().loadLastFlushedIndex();
    raft.crash(
        B,
        data -> {
          final var storage =
              RaftStorage.builder(new SimpleMeterRegistry()).withDirectory(data.toFile()).build();
          try (final var meta = storage.openMetaStore();
              final var log = storage.openLog(meta, () -> null)) {
            if (log.getLastIndex() > flushed) {
              log.deleteAfter(flushed);
            }
          } catch (final Exception e) {
            throw new AssertionError(e);
          }
        });
    electWithout(A, B, C);
    System.out.printf(
        "PROBE power-loss flushFails=%s: committed(A)=%d, B=%s/t%d commit=%d, C=%s/t%d commit=%d%n",
        flushFails,
        entry,
        ctx(B).getRole(),
        ctx(B).getTerm(),
        ctx(B).getCommitIndex(),
        ctx(C).getRole(),
        ctx(C).getTerm(),
        ctx(C).getCommitIndex());
    raft.assertAllLogsEqual();
  }

  /** The consequence of the crash between the write of the term and of the vote. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void electedLeaderHasAllCommittedEntries(final boolean crash) throws Exception {
    start(5);
    final var n = MemberId.from("2");
    final var o = MemberId.from("3");
    final var x = MemberId.from("4");
    replicateTo(B, n, o, x);

    // given - A and X are candidates in the same term. N votes for X, B and O vote for A.
    ctx(A).transition(Role.FOLLOWER);
    raft.runUntilDone(A);
    members.forEach(this::dropAll);
    raft.getServerProtocol(A).breakLinkTo(n);
    raft.getServerProtocol(A).breakLinkTo(x);
    List.of(A, B, o).forEach(m -> raft.getServerProtocol(x).breakLinkTo(m));
    ctx(A).transition(Role.CANDIDATE);
    ctx(x).transition(Role.CANDIDATE);
    raft.runUntilDone(A);
    raft.runUntilDone(x);
    for (int i = 0; i < 5 && ctx(A).getRole() != Role.LEADER; i++) {
      List.of(B, o, n).forEach(this::deliver);
      deliver(x);
      deliver(A);
    }
    // O gets nothing from A as a leader
    raft.getServerProtocol(A).breakLinkTo(o);
    dropAll(o);
    assertThat(ctx(A).getRole()).isEqualTo(Role.LEADER);
    assertThat(ctx(x).getRole()).isEqualTo(Role.CANDIDATE);
    assertThat(ctx(x).getTerm()).isEqualTo(ctx(A).getTerm());
    assertThat(ctx(n).getLastVotedFor()).isEqualTo(x);
    raft.assertAtMostOneLeader();

    // A commits an entry with B and N, while O is unreachable
    raft.getServerProtocol(A).repairLinkTo(n);
    raft.clientAppendOnLeader();
    // longer than the timeout of the requests to N that were lost
    for (int i = 0; i < 60; i++) {
      raft.tickHeartbeatTimeout(A);
      List.of(B, n).forEach(this::deliver);
      deliver(A);
    }
    final long committed = ctx(A).getCommitIndex();
    assertThat(committed).isEqualTo(ctx(A).getLog().getLastIndex());
    assertThat(ctx(n).getLog().getLastIndex()).isEqualTo(committed);

    // when - N learns of the next term, and can crash after the write of the term and before the
    // write of the vote. X then starts an election in that term. It reaches N and O.
    List.of(B, n, o, x).forEach(m -> raft.getServerProtocol(A).breakLinkTo(m));
    raft.getServerProtocol(x).repairLinkTo(o);
    final long nextTerm = ctx(A).getTerm() + 1;
    raft.crash(
        n,
        data -> {
          try (final var meta =
              RaftStorage.builder(new SimpleMeterRegistry())
                  .withDirectory(data.toFile())
                  .build()
                  .openMetaStore()) {
            meta.storeTerm(nextTerm);
            if (!crash) {
              meta.clearVote();
            }
          }
        });
    for (int i = 0; i < 100 && ctx(x).getTerm() < nextTerm; i++) {
      raft.tickHeartbeatTimeout(x);
      raft.runUntilDone(x);
    }
    for (int i = 0; i < 4 && ctx(x).getRole() != Role.LEADER; i++) {
      deliver(o);
      deliver(n);
      deliver(x);
    }
    final var elected = ctx(x).getRole();
    for (int i = 0; i < 60; i++) {
      deliver(o);
      deliver(n);
      deliver(x);
      raft.tickHeartbeatTimeout(x);
    }

    // then
    System.out.printf(
        "PROBE completeness crash=%s: committed(A)=%d role(X)=%s/t%d; end: X commit=%d N commit=%d last=%d O commit=%d%n",
        crash,
        committed,
        elected,
        nextTerm,
        ctx(x).getCommitIndex(),
        ctx(n).getCommitIndex(),
        ctx(n).getLog().getLastIndex(),
        ctx(o).getCommitIndex());
    assertThat(elected)
        .describedAs("X does not have the committed entry")
        .isNotEqualTo(Role.LEADER);
    raft.assertAllLogsEqual();
  }

  /** Section 5.5: Raft RPCs are idempotent, and messages can be delayed and duplicated. */
  @Test
  void delayedAppendFromTheLogStartIsHarmless() throws Exception {
    start(3);
    replicateTo(B, C);
    final var first =
        raft.getServerProtocol(A).getSentRequests().stream()
            .filter(VersionedAppendRequest.class::isInstance)
            .map(VersionedAppendRequest.class::cast)
            .filter(r -> r.prevLogIndex() == 0 && !r.entries().isEmpty())
            .findFirst()
            .orElseThrow();
    // B compacts its log
    for (int i = 0; i < 400; i++) {
      raft.clientAppendOnLeader();
      raft.runUntilDone(A);
      replicateOnce(B, C);
    }
    replicateTo(B, C);
    raft.takeSnapshot(B, ctx(B).getCommitIndex());
    raft.runUntilDone(B);
    ctx(B).getLog().deleteUntil(ctx(B).getCommitIndex());
    assertThat(ctx(B).getLog().getFirstIndex()).isGreaterThan(1);
    assertThat(first.term()).isEqualTo(ctx(B).getTerm());
    final long last = ctx(B).getLog().getLastIndex();

    // when - the first append of this term arrives once more
    raft.getServerProtocol(A).append(B, first);
    Throwable failure = null;
    try {
      deliver(B);
    } catch (final Throwable t) {
      failure = t;
    }
    System.out.printf(
        "PROBE duplicate-first-append: last %d->%d failure=%s%n",
        last, ctx(B).getLog().getLastIndex(), failure == null ? null : failure.getMessage());

    // then
    assertThat(ctx(B).getLog().getLastIndex()).isEqualTo(last);
    assertThat(failure).describedAs("uncaught exception, makes the member INACTIVE").isNull();
  }

  /** Section 6: a vote request is ignored within the election timeout of hearing from a leader. */
  @Test
  void followerOfALiveLeaderIgnoresPollsAndVotes() throws Exception {
    start(3);
    replicateTo(B, C);
    final long term = ctx(A).getTerm();
    final long last = ctx(C).getLog().getLastIndex();
    final long lastTerm = ctx(C).getLog().getLastEntry().term();
    // B heard from A just now
    raft.tickHeartbeatTimeout(A);
    deliver(B);
    assertThat(ctx(B).getLeader().memberId()).isEqualTo(A);

    final var poll =
        raft.getServerProtocol(C)
            .poll(
                B,
                PollRequest.builder()
                    .withTerm(term)
                    .withCandidate(C)
                    .withLastLogIndex(last)
                    .withLastLogTerm(lastTerm)
                    .build());
    final var vote =
        raft.getServerProtocol(C)
            .vote(
                B,
                VoteRequest.builder()
                    .withTerm(term + 1)
                    .withCandidate(C)
                    .withLastLogIndex(last)
                    .withLastLogTerm(lastTerm)
                    .build());
    deliver(B);
    deliver(C);
    System.out.printf(
        "PROBE live-leader: poll accepted=%s voted=%s term %d->%d%n",
        poll.join().accepted(), vote.join().voted(), term, ctx(B).getTerm());
    assertThat(vote.join().voted()).isFalse();
    assertThat(ctx(B).getTerm()).isEqualTo(term);
    assertThat(poll.join().accepted()).isFalse();
  }

  /** A single broken link must not depose a leader that has a quorum, again and again. */
  @ParameterizedTest
  @CsvSource({"0,1", "0,2", "1,2"})
  void singleBrokenLinkDoesNotChangeTheLeaderRepeatedly(final String from, final String to)
      throws Exception {
    start(3);
    replicateTo(B, C);
    raft.getServerProtocol(MemberId.from(from)).breakLinkTo(MemberId.from(to));
    raft.getServerProtocol(MemberId.from(to)).breakLinkTo(MemberId.from(from));
    int changes = 0;
    long term = ctx(A).getTerm();
    final long firstTerm = term;
    for (int step = 0; step < 2400; step++) { // 10 simulated minutes
      raft.tick(Duration.ofMillis(250));
      for (int j = 0; j < 4; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
      for (final var member : members) {
        if (ctx(member).getRole() == Role.LEADER && ctx(member).getTerm() > term) {
          changes++;
          term = ctx(member).getTerm();
        }
      }
    }
    System.out.printf(
        "PROBE broken-link %s-%s: leaderChanges=%d term %d->%d roles=%s%n",
        from, to, changes, firstTerm, term, members.stream().map(m -> ctx(m).getRole()).toList());
    assertThat(changes).isLessThanOrEqualTo(1);
  }

  /** Figure 13, rule 1: reply immediately if term &lt; currentTerm, i.e. without any effect. */
  @Test
  void staleInstallDoesNotAbortTheSnapshotOfTheCurrentLeader() throws Exception {
    start(3);
    replicateTo(B, C);
    final long term = ctx(B).getTerm();
    raft.getServerProtocol(A).install(B, install(term + 1, A, 1000, "1000-1-1-1-0-0"));
    deliver(B);
    final var started = new ArrayList<String>();
    ctx(B)
        .addSnapshotReplicationListener(
            new SnapshotReplicationListener() {
              @Override
              public void onSnapshotReplicationStarted() {
                started.add("started");
              }

              @Override
              public void onSnapshotReplicationCompleted(final long t) {
                started.add("ended");
              }
            });
    raft.runUntilDone(B);
    assertThat(started).containsExactly("started");

    // when - a leader of an earlier term sends a chunk of another snapshot
    raft.getServerProtocol(C).install(B, install(term, C, 900, "900-1-1-1-0-0"));
    deliver(B);

    System.out.printf("PROBE stale-install: events=%s%n", started);
    assertThat(started).containsExactly("started");
  }

  /** Section 5.4.1 with section 7: the last entry of an empty log is the one of the snapshot. */
  @Test
  void memberWithOnlyASnapshotDoesNotVoteForAnEmptyLog() throws Exception {
    // given - B has only a snapshot
    start(3);
    replicateTo(B, C);
    for (int i = 0; i < 5; i++) {
      raft.clientAppendOnLeader();
    }
    replicateTo(B, C);
    raft.takeSnapshot(B, ctx(B).getCommitIndex());
    raft.runUntilDone(B);
    final long snapshot = ctx(B).getCurrentSnapshotIndex();
    ctx(B).getLog().reset(snapshot + 1); // what a snapshot install leaves behind
    assertThat(ctx(B).getLog().isEmpty()).isTrue();

    final var vote =
        raft.getServerProtocol(C)
            .vote(
                B,
                VoteRequest.builder()
                    .withTerm(ctx(B).getTerm() + 1)
                    .withCandidate(C)
                    .withLastLogIndex(1)
                    .withLastLogTerm(1)
                    .build());
    deliver(B);
    deliver(C);
    System.out.printf(
        "PROBE empty-log-vote: snapshot=%d voted for lastLogIndex=1: %s%n",
        snapshot, vote.join().voted());
    assertThat(vote.join().voted()).isFalse();
  }

  /** Section 6, third issue: a removed server that keeps running must not disrupt the cluster. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void removedServerDoesNotDisruptTheCluster(final boolean clientTraffic) throws Exception {
    // given - C leaves, and the configuration without C is committed
    start(3);
    replicateTo(B, C);
    final var left = raft.leave(C);
    for (int i = 0; i < 200 && !left.isDone(); i++) {
      raft.tickHeartbeatTimeout();
      for (int j = 0; j < 4; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
    }
    assertThat(left).isDone();
    assertThat(ctx(A).getCluster().getConfiguration().newMembers()).hasSize(2);
    final long term = ctx(A).getTerm();

    // when - C keeps running, and hears nothing from the leader for 5 simulated minutes
    int changes = 0;
    long lastTerm = term;
    for (int step = 0; step < 1200; step++) {
      if (clientTraffic && step % 4 == 0) {
        members.stream().filter(m -> ctx(m).getRole() == Role.LEADER).forEach(raft::clientAppend);
      }
      raft.tick(Duration.ofMillis(250));
      for (int j = 0; j < 4; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
      final long now = Math.max(ctx(A).getTerm(), ctx(B).getTerm());
      if (now > lastTerm) {
        changes++;
        lastTerm = now;
      }
    }

    // then
    System.out.printf(
        "PROBE removed-server traffic=%s: C=%s/t%d config(C)=%d members, term of A,B %d->%d (%d increases), roles %s/%s%n",
        clientTraffic,
        ctx(C).getRole(),
        ctx(C).getTerm(),
        ctx(C).getCluster().getConfiguration().newMembers().size(),
        term,
        lastTerm,
        changes,
        ctx(A).getRole(),
        ctx(B).getRole());
    assertThat(changes).isZero();
  }

  // ---------------------------------------------------------------------------------------------

  private InstallRequest install(
      final long term, final MemberId leader, final long index, final String snapshotId) {
    final var chunk = new SnapshotChunkImpl(new Chunk(snapshotId, new byte[] {1, 2, 3}));
    return InstallRequest.builder()
        .withCurrentTerm(term)
        .withLeader(leader)
        .withIndex(index)
        .withTerm(1)
        .withVersion(1)
        .withData(chunk.toByteBuffer())
        .withChunkId(ByteBuffer.wrap("chunk-0".getBytes()))
        .withNextChunkId(ByteBuffer.wrap("chunk-1".getBytes()))
        .withInitial(true)
        .withComplete(false)
        .build();
  }

  private void start(final int count) throws Exception {
    raft = new ControllableRaftContexts(count);
    raft.setup(directory, new Random(1));
    members = IntStream.range(0, count).mapToObj(i -> MemberId.from(String.valueOf(i))).toList();
    for (int i = 0; i < 100 && ctx(A).getRole() != Role.LEADER; i++) {
      raft.tickElectionTimeout(A);
      for (int j = 0; j < 6; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
    }
    assertThat(ctx(A).getRole()).isEqualTo(Role.LEADER);
    raft.assertAtMostOneLeader();
    raft.clientAppendOnLeader();
  }

  private void electWithout(final MemberId unreachable, final MemberId... others) {
    for (int i = 0; i < 40; i++) {
      raft.tickElectionTimeout(others[i % others.length]);
      for (int j = 0; j < 6; j++) {
        dropAll(unreachable);
        for (final var member : others) {
          deliver(member);
        }
      }
    }
  }

  private void replicateOnce(final MemberId... followers) {
    for (final var follower : followers) {
      deliver(follower);
    }
    deliver(A);
  }

  private void replicateTo(final MemberId... followers) {
    for (int i = 0; i < 200; i++) {
      replicateOnce(followers);
      if (members.stream()
          .allMatch(m -> ctx(m).getCommitIndex() == ctx(A).getLog().getLastIndex())) {
        return;
      }
      raft.tickHeartbeatTimeout(A);
    }
    throw new AssertionError("not replicated");
  }

  private void deliver(final MemberId member) {
    raft.getServerProtocol(member).receiveAll();
    raft.runUntilDone(member);
  }

  private void dropAll(final MemberId member) {
    raft.getServerProtocol(member).dropAllMessages();
  }

  private RaftContext ctx(final MemberId member) {
    return raft.getRaftContext(member);
  }

  private record Chunk(String getSnapshotId, byte[] getContent) implements SnapshotChunk {
    @Override
    public int getTotalCount() {
      return 2;
    }

    @Override
    public String getChunkName() {
      return "chunk-0";
    }

    @Override
    public long getChecksum() {
      final var crc = new java.util.zip.CRC32C();
      crc.update(getContent);
      return crc.getValue();
    }

    @Override
    public long getFileBlockPosition() {
      return 0;
    }

    @Override
    public long getTotalFileSize() {
      return 3;
    }

    @Override
    public long getContentLength() {
      return 3;
    }
  }
}
