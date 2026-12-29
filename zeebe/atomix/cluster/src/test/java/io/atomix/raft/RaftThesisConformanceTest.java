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
import io.atomix.raft.snapshot.impl.SnapshotChunkImpl;
import io.atomix.raft.storage.RaftStorage;
import io.camunda.zeebe.snapshots.SnapshotChunk;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Second pass: every test asserts what Ongaro's thesis requires, or what etcd raft does where the
 * thesis leaves it open. A failing test is a deviation.
 */
final class RaftThesisConformanceTest {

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

  // TESTS

  /**
   * The split brain that E1 could lead to: C_old = {A, B, C} with learners D and E, and a joint
   * configuration J to C_new = {C, D, E} that only the Configure RPC delivers. The test drives the
   * sequence and checks Election Safety and State Machine Safety at the end.
   */
  @Test
  void abandonedJointConfigurationDoesNotSplitTheCluster() throws Exception {
    start(5);
    final var c = MemberId.from("2");
    final var d = MemberId.from("3");
    final var e = MemberId.from("4");
    replicateTo(B, c, d, e);
    // given - A, B, C are voters, D and E learners
    reconfigureAndCommit(
        List.of(
            member(A, Type.ACTIVE),
            member(B, Type.ACTIVE),
            member(c, Type.ACTIVE),
            member(d, Type.PROMOTABLE),
            member(e, Type.PROMOTABLE)));
    members.forEach(this::dropAll);
    final long t1 = ctx(A).getTerm();

    // step 1 - A appends J (old {A,B,C}, new {C,D,E}); only its Configure RPC reaches C, D, E,
    // nothing reaches B. A crashes and loses the entry.
    raft.getServerProtocol(A).breakLinkTo(B);
    raft.getServerProtocol(A)
        .reconfigure(
            A,
            ReconfigureRequest.builder()
                .withIndex(ctx(A).getCluster().getConfiguration().index())
                .withTerm(ctx(A).getCluster().getConfigurationTerm())
                .withMembers(
                    List.of(
                        member(A, Type.PASSIVE),
                        member(B, Type.PASSIVE),
                        member(c, Type.ACTIVE),
                        member(d, Type.ACTIVE),
                        member(e, Type.ACTIVE)))
                .from(A.id())
                .build());
    raft.getServerProtocol(A).receiveNextMessage();
    raft.runUntilDone(A);
    final long i = ctx(A).getCluster().getConfiguration().index();
    final boolean joint = ctx(A).getCluster().inJointConsensus();
    List.of(c, d, e).forEach(m -> raft.getServerProtocol(m).receiveNextMessage());
    List.of(c, d, e).forEach(raft::runUntilDone);
    deliver(A);
    List.of(c, d, e).forEach(this::dropAll);
    isolate(A);
    raft.crash(A, data -> truncate(data, i - 1));
    isolate(A);
    probe("1 J appended at " + i + " joint=" + joint + ", A crashed");

    // step 2 - B is elected under C_old with C's vote, and commits its initial entry at i
    elect(B, Set.of(A));
    for (int k = 0; k < 20; k++) {
      raft.tickHeartbeatTimeout(B);
      round(Set.of(A));
    }
    probe("2 B leads");

    // step 3 - B restarts; C campaigns under J
    raft.crash(B, data -> {});
    elect(c, Set.of(A));
    probe("3 C campaigned");

    // step 4 - C leads and replicates, with A still down
    for (int k = 0; k < 30; k++) {
      members.stream()
          .filter(m -> ctx(m).getRole() == Role.LEADER)
          .forEach(raft::tickHeartbeatTimeout);
      round(Set.of(A));
    }
    probe("4 C replicated");

    // step 5 - A restarts; {A, B} is cut off from {C, D, E}; B campaigns
    repair(A);
    raft.crash(A, data -> {});
    for (final var x : List.of(A, B)) {
      for (final var y : List.of(c, d, e)) {
        raft.getServerProtocol(x).breakLinkTo(y);
        raft.getServerProtocol(y).breakLinkTo(x);
      }
    }
    elect(B, Set.of());
    for (int k = 0; k < 30; k++) {
      members.stream()
          .filter(m -> ctx(m).getRole() == Role.LEADER)
          .forEach(raft::tickHeartbeatTimeout);
      round(Set.of());
    }
    probe("5 partitioned, B campaigned");

    // then
    final var leaders = members.stream().filter(m -> ctx(m).getRole() == Role.LEADER).toList();
    assertThat(leaders).hasSizeLessThanOrEqualTo(1);
    raft.assertAllLogsEqual();
  }

  private void probe(final String step) {
    System.out.printf(
        "PROBE e1 step %s: %s%n",
        step,
        members.stream()
            .map(
                m -> {
                  final var cfg = ctx(m).getCluster().getConfiguration();
                  final var stored = ctx(m).getMetaStore().loadConfiguration();
                  return "%s=%s/t%d last=%d commit=%d cfg=%d%s stored=%d"
                      .formatted(
                          m.id(),
                          ctx(m).getRole(),
                          ctx(m).getTerm(),
                          ctx(m).getLog().getLastIndex(),
                          ctx(m).getCommitIndex(),
                          cfg.index(),
                          cfg.requiresJointConsensus() ? "J" : "",
                          stored == null ? -1 : stored.index());
                })
            .toList());
  }

  private void elect(final MemberId candidate, final Set<MemberId> down) {
    for (int k = 0; k < 40 && ctx(candidate).getRole() != Role.LEADER; k++) {
      raft.tickElectionTimeout(candidate);
      for (int j = 0; j < 6; j++) {
        round(down);
      }
    }
  }

  private void round(final Set<MemberId> down) {
    down.forEach(this::dropAll);
    members.stream().filter(m -> !down.contains(m)).forEach(this::deliver);
    down.forEach(this::dropAll);
  }

  private void isolate(final MemberId x) {
    for (final var y : members) {
      if (!x.equals(y)) {
        raft.getServerProtocol(x).breakLinkTo(y);
        raft.getServerProtocol(y).breakLinkTo(x);
      }
    }
    dropAll(x);
  }

  private void repair(final MemberId x) {
    for (final var y : members) {
      raft.getServerProtocol(x).repairLinkTo(y);
      raft.getServerProtocol(y).repairLinkTo(x);
    }
  }

  private static void truncate(final Path data, final long last) {
    final var storage =
        RaftStorage.builder(new SimpleMeterRegistry()).withDirectory(data.toFile()).build();
    try (final var meta = storage.openMetaStore();
        final var log = storage.openLog(meta, () -> null)) {
      if (log.getLastIndex() > last) {
        log.deleteAfter(last);
      }
    } catch (final Exception ex) {
      throw new AssertionError(ex);
    }
  }

  private static RaftMember member(final MemberId id, final Type type) {
    return new DefaultRaftMember(id, type, Instant.now());
  }

  private void reconfigureAndCommit(final List<RaftMember> target) {
    final var response =
        raft.getServerProtocol(A)
            .reconfigure(
                A,
                ReconfigureRequest.builder()
                    .withIndex(ctx(A).getCluster().getConfiguration().index())
                    .withTerm(ctx(A).getCluster().getConfigurationTerm())
                    .withMembers(target)
                    .from(A.id())
                    .build());
    for (int k = 0; k < 100; k++) {
      raft.tickHeartbeatTimeout(A);
      round(Set.of());
      final long index = ctx(A).getCluster().getConfiguration().index();
      if (k > 5
          && response.isDone()
          && index > 0
          && !ctx(A).getCluster().inJointConsensus()
          && members.stream()
              .allMatch(
                  m ->
                      ctx(m).getCommitIndex() >= index
                          && ctx(m).getCluster().getConfiguration().index() == index)) {
        return;
      }
    }
    throw new AssertionError("reconfiguration did not commit: " + response.getNow(null));
  }

  /**
   * Thesis 9.6 (and etcd raft): a pre-vote does not change the receiver's term, so a server that
   * cannot win cannot disrupt the cluster with it.
   */
  @Test
  void rejectedPollDoesNotChangeTheTermOfTheReceiver() throws Exception {
    start(3);
    replicateTo(B, C);
    final long term = ctx(A).getTerm();

    // when - C, with a term two ahead and an empty log, polls B
    final var poll =
        raft.getServerProtocol(C)
            .poll(
                B,
                PollRequest.builder()
                    .withTerm(term + 2)
                    .withCandidate(C)
                    .withLastLogIndex(0)
                    .withLastLogTerm(0)
                    .build());
    deliver(B);
    deliver(C);
    final long termOfB = ctx(B).getTerm();
    final var leaderOfB = ctx(B).getLeader();
    // and A sends its next heartbeat
    for (int i = 0; i < 3; i++) {
      raft.tickHeartbeatTimeout(A);
      deliver(B);
      deliver(A);
    }

    // then
    System.out.printf(
        "PROBE poll-term: accepted=%s, B term %d->%d leader=%s; then A=%s/t%d%n",
        poll.join().accepted(), term, termOfB, leaderOfB, ctx(A).getRole(), ctx(A).getTerm());
    assertThat(poll.join().accepted()).isFalse();
    assertThat(termOfB).isEqualTo(term);
    assertThat(ctx(A).getRole()).isEqualTo(Role.LEADER);
  }

  /**
   * Thesis 3.5 and etcd raft (findConflictByTerm): the leader finds the point of divergence with a
   * follower in about one round trip per term, not one per entry.
   */
  @Test
  void leaderFindsTheDivergencePointInFewRoundTrips() throws Exception {
    // given - five members; A leads, and its uncommitted tail reaches only B
    start(5);
    final var c = MemberId.from("2");
    final var d = MemberId.from("3");
    final var e = MemberId.from("4");
    replicateTo(B, c, d, e);
    List.of(c, d, e).forEach(m -> raft.getServerProtocol(A).breakLinkTo(m));
    for (int i = 0; i < 60; i++) {
      raft.clientAppendOnLeader();
      raft.runUntilDone(A);
      deliver(B);
      deliver(A);
    }
    final long divergence = ctx(A).getCommitIndex();
    assertThat(ctx(B).getLog().getLastIndex()).isGreaterThan(divergence + 50);

    // A and B are cut off; C is elected by C, D and E and commits 60 other entries
    for (final var m : members) {
      for (final var o : members) {
        if ((m.equals(A) || m.equals(B)) != (o.equals(A) || o.equals(B))) {
          raft.getServerProtocol(m).breakLinkTo(o);
        }
      }
    }
    for (int i = 0; i < 40 && ctx(c).getRole() != Role.LEADER; i++) {
      raft.tickElectionTimeout(c);
      for (int j = 0; j < 4; j++) {
        dropAll(A);
        dropAll(B);
        List.of(c, d, e).forEach(this::deliver);
      }
    }
    assertThat(ctx(c).getRole()).isEqualTo(Role.LEADER);
    for (int i = 0; i < 60; i++) {
      raft.getRaftContext(c);
      raft.clientAppend(c);
      raft.runUntilDone(c);
      dropAll(A);
      dropAll(B);
      List.of(d, e).forEach(this::deliver);
      deliver(c);
    }
    for (int i = 0; i < 10; i++) {
      raft.tickHeartbeatTimeout(c);
      dropAll(A);
      dropAll(B);
      List.of(d, e).forEach(this::deliver);
      deliver(c);
    }
    final long target = ctx(c).getCommitIndex();
    assertThat(target).isGreaterThan(divergence + 50);

    // when - B can reach C again
    raft.getServerProtocol(B).repairLinkTo(c);
    raft.getServerProtocol(c).repairLinkTo(B);
    int roundTrips = 0;
    for (; roundTrips < 1000; roundTrips++) {
      if (ctx(B).getCommitIndex() >= target) {
        break;
      }
      if (roundTrips % 8 == 0) {
        raft.tickHeartbeatTimeout(c);
      }
      dropAll(A);
      List.of(d, e).forEach(this::deliver);
      deliver(B);
      deliver(c);
    }

    // then
    System.out.printf(
        "PROBE backtracking: divergent entries on B=%d, round trips until B has C's log=%d, "
            + "installs to B=%d%n",
        60, roundTrips, raft.getServerProtocol(B).getReceivedInstallRequests());
    assertThat(roundTrips).isLessThanOrEqualTo(5);
  }

  /** Thesis 3.10: the leader brings the target up to date before it sends TimeoutNow. */
  @Test
  void handOffMovesLeadershipToALaggingTarget() throws Exception {
    // given - B lags behind A by 20 entries, C is up to date
    start(3);
    replicateTo(B, C);
    final long term = ctx(A).getTerm();
    for (int i = 0; i < 20; i++) {
      raft.clientAppendOnLeader();
      raft.runUntilDone(A);
      dropAll(B);
      deliver(C);
      deliver(A);
    }
    assertThat(ctx(B).getLog().getLastIndex()).isLessThan(ctx(A).getLog().getLastIndex());

    // when - A hands leadership off to B
    final var leaderRole = (io.atomix.raft.roles.LeaderRole) ctx(A).getRaftRole();
    final var result = new java.util.concurrent.atomic.AtomicReference<Object>();
    ctx(A)
        .getThreadContext()
        .execute(
            () -> leaderRole.handOffTo(B).whenComplete((r, t) -> result.set(r != null ? r : t)));
    long elapsed = 0;
    for (int i = 0;
        i < 200
            && members.stream()
                .noneMatch(m -> ctx(m).getRole() == Role.LEADER && ctx(m).getTerm() > term);
        i++) {
      raft.tick(Duration.ofMillis(250));
      elapsed += 250;
      for (int j = 0; j < 4; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
    }

    // then
    final var leader = members.stream().filter(m -> ctx(m).getRole() == Role.LEADER).toList();
    System.out.printf(
        "PROBE hand-off to lagging target: result=%s leader=%s term %d->%d, %d ms without a leader%n",
        result.get(), leader, term, ctx(A).getTerm(), elapsed);
    assertThat(leader).containsExactly(B);
    assertThat(ctx(B).getTerm()).isEqualTo(term + 1);
  }

  /**
   * Thesis 4.1: a configuration takes effect when it is added to a server's log, and a server falls
   * back to the previous one when the entry is removed. A configuration that never reached a
   * follower's log must not become that follower's committed configuration.
   */
  @Test
  void followerDoesNotCommitAConfigurationThatIsNotInItsLog() throws Exception {
    // given - A leads, and the logs of all members are equal
    start(3);
    replicateTo(B, C);
    members.forEach(this::dropAll);
    final var before = ctx(A).getCluster().getConfiguration();
    final long last = ctx(A).getLog().getLastIndex();

    // when - A appends a configuration J that demotes C. Only the Configure RPC of J reaches B,
    // and no member receives the entry of J.
    raft.getServerProtocol(A)
        .reconfigure(
            A,
            ReconfigureRequest.builder()
                .withIndex(before.index())
                .withTerm(ctx(A).getCluster().getConfigurationTerm())
                .withMembers(
                    List.<RaftMember>of(
                        new DefaultRaftMember(A, Type.ACTIVE, Instant.now()),
                        new DefaultRaftMember(B, Type.ACTIVE, Instant.now()),
                        new DefaultRaftMember(C, Type.PASSIVE, Instant.now())))
                .from(A.id())
                .build());
    raft.getServerProtocol(A).receiveNextMessage();
    raft.runUntilDone(A);
    final long jIndex = ctx(A).getCluster().getConfiguration().index();
    assertThat(jIndex).isGreaterThan(last);
    dropAll(C);
    raft.getServerProtocol(B).receiveNextMessage(); // the Configure RPC of J
    raft.runUntilDone(B);
    final var configOfB = ctx(B).getCluster().getConfiguration();
    deliver(A); // A answers with the append of J
    dropAll(B);
    dropAll(C);

    // A loses the unflushed entry of J in a crash
    raft.crash(
        A,
        data -> {
          final var storage =
              RaftStorage.builder(new SimpleMeterRegistry()).withDirectory(data.toFile()).build();
          try (final var meta = storage.openMetaStore();
              final var log = storage.openLog(meta, () -> null)) {
            if (log.getLastIndex() >= jIndex) {
              log.deleteAfter(jIndex - 1);
            }
          } catch (final Exception e) {
            throw new AssertionError(e);
          }
        });
    assertThat(ctx(A).getLog().getLastIndex()).isLessThan(jIndex);
    assertThat(ctx(B).getLog().getLastIndex()).isLessThan(jIndex);

    // C is elected in the next term under the old configuration, and commits its initial entry
    for (int i = 0; i < 40 && ctx(C).getRole() != Role.LEADER; i++) {
      raft.tickElectionTimeout(C);
      for (int j = 0; j < 6; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
    }
    for (int i = 0; i < 30; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
    }

    // then
    final var leader = members.stream().filter(m -> ctx(m).getRole() == Role.LEADER).toList();
    System.out.printf(
        "PROBE config-from-rpc: J index=%d, B adopted J=%s; leader=%s/t%d config index=%d; "
            + "B commit=%d log last=%d config index=%d stored index=%d, C in B's config: %s, in leader's: %s%n",
        jIndex,
        configOfB.index() == jIndex,
        leader,
        ctx(C).getTerm(),
        ctx(C).getCluster().getConfiguration().index(),
        ctx(B).getCommitIndex(),
        ctx(B).getLog().getLastIndex(),
        ctx(B).getCluster().getConfiguration().index(),
        ctx(B).getMetaStore().loadConfiguration().index(),
        type(B, C),
        type(C, C));
    System.out.printf(
        "PROBE config-from-rpc: B stored=%s; C's=%s%n",
        ctx(B).getMetaStore().loadConfiguration(), ctx(C).getCluster().getConfiguration());
    final var storedOfB = ctx(B).getMetaStore().loadConfiguration();
    final var configOfC = ctx(C).getCluster().getConfiguration();

    // and B, after a restart, becomes the leader
    raft.crash(B, data -> {});
    raft.transferLeadershipTo(B);
    for (int i = 0; i < 40 && ctx(B).getRole() != Role.LEADER; i++) {
      raft.processAllMessage();
      raft.runUntilDone();
      if (i % 5 == 4) {
        raft.tickElectionTimeout(B);
      }
    }
    for (int i = 0; i < 40; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
    }
    System.out.printf(
        "PROBE config-from-rpc after B leads: roles=%s; C's type in configs of A,B,C=%s,%s,%s; "
            + "joint=%s; configs: %s%n",
        members.stream().map(m -> ctx(m).getRole() + "/t" + ctx(m).getTerm()).toList(),
        newType(A, C),
        newType(B, C),
        newType(C, C),
        ctx(B).getCluster().inJointConsensus(),
        ctx(B).getCluster().getConfiguration());

    // then - the configuration that a leader dropped is neither committed nor enacted
    assertThat(leader).containsExactly(C);
    assertThat(storedOfB.index()).isEqualTo(configOfC.index());
    assertThat(newType(B, C)).isEqualTo(Type.ACTIVE);
  }

  private Type newType(final MemberId of, final MemberId member) {
    return ctx(of).getCluster().getConfiguration().newMembers().stream()
        .filter(m -> m.memberId().equals(member))
        .map(RaftMember::getType)
        .findFirst()
        .orElse(null);
  }

  private Type type(final MemberId of, final MemberId member) {
    return ctx(of).getCluster().getConfiguration().allMembers().stream()
        .filter(m -> m.memberId().equals(member))
        .map(RaftMember::getType)
        .findFirst()
        .orElse(null);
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
