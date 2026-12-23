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

import static io.atomix.raft.cluster.RaftMember.Type.ACTIVE;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.impl.ReconfigurationHelper;
import io.atomix.raft.protocol.PollRequest;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The cluster loses a region with two of four replicas, and the survivors force-remove its members.
 * These members continue to run with entries that the survivors do not have. Then the network comes
 * back. The removed members must not become leader, and the survivors must keep their forced
 * configuration.
 *
 * <p>When the removed members return before the survivors elect a leader, they have the same term
 * and a longer log. Then only the non-member check in {@code AbstractRole#shouldAcceptRequest}
 * prevents a vote of the survivors for them.
 */
final class ForceConfigureRemovedMembersReturnTest {

  private static final Logger LOG =
      LoggerFactory.getLogger(ForceConfigureRemovedMembersReturnTest.class);
  private static final List<Integer> SURVIVORS = List.of(0, 2);
  private static final List<Integer> REMOVED = List.of(1, 3);
  private static final int UNCOMMITTED_ENTRIES = 50;
  private static final Duration STEP_DOWN_DEADLINE = Duration.ofSeconds(10);

  @TempDir Path directory;
  private ControllableRaftContexts raft;
  private boolean removedMemberWasLeader;
  private long partitionTerm;

  @BeforeEach
  void setUp() throws Exception {
    // The step-down check of an isolated leader uses the wall clock. The test does not control the
    // wall clock. A short timeout lets the leader step down after its failed heartbeats.
    raft =
        new ControllableRaftContexts(
            4, config -> config.setMaxQuorumResponseTimeout(Duration.ofMillis(1)));
    raft.setup(directory, new Random(1));
  }

  @AfterEach
  void tearDown() throws Exception {
    raft.shutdown();
  }

  @Test
  void shouldNotElectRemovedMemberWhenSurvivorsElectedLeaderBeforeReturn() {
    // given
    removedRegionHoldsUncommittedEntries();

    // when
    final var forced = forceConfigureSurvivors();
    runSurvivorsUntil(() -> forced.isDone() && survivorIsLeader(), true);
    logState("before return");
    reconnect();

    // then
    assertSurvivorsKeepControl();
  }

  @Test
  void shouldNotElectRemovedMemberWhenItReturnsBeforeSurvivorsElectLeader() {
    // given
    removedRegionHoldsUncommittedEntries();

    // when
    final var forced = forceConfigureSurvivors();
    // no ticks: the survivors apply the forced configuration but do not start an election
    runSurvivorsUntil(forced::isDone, false);
    assertThat(survivorIsLeader()).isFalse();
    logState("before return");
    // a removed member starts its election before any survivor does
    removedMemberCampaignsFirst();
    logState("after first campaign");
    reconnect();

    // then
    assertSurvivorsKeepControl();
  }

  private void removedRegionHoldsUncommittedEntries() {
    for (int i = 0; i < 100 && !raft.getRaftContext(1).isLeader(); i++) {
      raft.runUntilDone();
      raft.processAllMessage();
      raft.tickElectionTimeout(1);
      raft.runUntilDone();
      raft.processAllMessage();
    }
    assertThat(raft.getRaftContext(1).isLeader()).isTrue();
    // registers the leader, so that clientAppendOnLeader finds it
    raft.assertAtMostOneLeader();
    for (int i = 0; i < 5; i++) {
      raft.clientAppendOnLeader();
    }
    for (int i = 0; i < 100 && !raft.hasCommittedAllEntries(); i++) {
      raft.runUntilDone();
      raft.processAllMessage();
      raft.tickHeartbeatTimeout();
    }
    assertThat(raft.hasCommittedAllEntries()).isTrue();
    assertThat(raft.getRaftContext(1).getCommitIndex()).isGreaterThan(5);

    // the network to the survivors fails; the leader continues to append without a quorum
    dropAll(List.of(0, 1, 2, 3));
    for (int i = 0; i < UNCOMMITTED_ENTRIES; i++) {
      raft.clientAppendOnLeader();
      runOnly(REMOVED, true);
      dropAll(SURVIVORS);
    }
    // the step-down needs wall-clock time to pass, so a fixed number of rounds can be too short
    final long deadline = System.nanoTime() + STEP_DOWN_DEADLINE.toNanos();
    while (removedMemberIsLeader() && System.nanoTime() < deadline) {
      runOnly(REMOVED, true);
      dropAll(SURVIVORS);
    }
    final var removedLeader = raft.getRaftContext(1);
    assertThat(removedLeader.getLog().getLastIndex()).isGreaterThan(removedLeader.getCommitIndex());
    assertThat(removedMemberIsLeader()).describedAs("the isolated leader stepped down").isFalse();
    partitionTerm =
        REMOVED.stream().mapToLong(m -> raft.getRaftContext(m).getTerm()).max().orElseThrow();
    recordLeadershipOfRemovedMembers();
    logState("after partition");
  }

  // A sample of the roles after a round can miss a leader that steps down in the same round. Role
  // change listeners fire only after the initial entry commits, so they can miss it too.
  private void recordLeadershipOfRemovedMembers() {
    for (final int m : REMOVED) {
      final var context = raft.getRaftContext(m);
      final var self = MemberId.from(String.valueOf(m));
      context.addLeaderElectionListener(
          leader -> {
            if (leader.memberId().equals(self) && context.getTerm() > partitionTerm) {
              removedMemberWasLeader = true;
            }
          });
    }
  }

  private CompletableFuture<Void> forceConfigureSurvivors() {
    dropAll(SURVIVORS);
    return new ReconfigurationHelper(raft.getRaftContext(0))
        .forceConfigure(Map.of(MemberId.from("0"), ACTIVE, MemberId.from("2"), ACTIVE));
  }

  private void runSurvivorsUntil(final BooleanSupplier done, final boolean tick) {
    for (int i = 0; i < 500 && !done.getAsBoolean(); i++) {
      runOnly(SURVIVORS, tick);
      dropAll(REMOVED);
    }
    assertThat(done.getAsBoolean()).isTrue();
  }

  private void removedMemberCampaignsFirst() {
    // with priority election, member 1 lowers its target priority on the first timeouts
    final var protocol = raft.getServerProtocol(1);
    final long pollsBefore = polls(protocol.getSentRequests());
    for (int i = 0; i < 10 && polls(protocol.getSentRequests()) == pollsBefore; i++) {
      raft.tickElectionTimeout(1);
      raft.runUntilDone(1);
    }
    assertThat(polls(protocol.getSentRequests()))
        .describedAs("member 1 sent a poll before the survivors")
        .isGreaterThan(pollsBefore);
    for (int i = 0; i < 10; i++) {
      // deliver requests and responses, but do not advance the time, so no request times out
      raft.runUntilDone();
      raft.processAllMessage();
      raft.runUntilDone();
    }
    raft.assertAtMostOneLeader();
  }

  private static long polls(final List<?> requests) {
    return requests.stream().filter(PollRequest.class::isInstance).count();
  }

  private void reconnect() {
    for (int i = 0; i < 300; i++) {
      raft.runUntilDone();
      raft.processAllMessage();
      raft.runUntilDone();
      REMOVED.forEach(raft::tickElectionTimeout);
      raft.tickHeartbeatTimeout();
      raft.assertAtMostOneLeader();
    }
    logState("after return");
  }

  private void assertSurvivorsKeepControl() {
    assertThat(removedMemberWasLeader).describedAs("a removed member became leader").isFalse();
    assertThat(survivorIsLeader()).describedAs("a survivor is leader").isTrue();
    for (final int m : SURVIVORS) {
      assertThat(members(raft.getRaftContext(m)))
          .describedAs("configuration of survivor %d", m)
          .containsExactlyInAnyOrder("0", "2");
    }
  }

  private boolean removedMemberIsLeader() {
    return REMOVED.stream().anyMatch(m -> raft.getRaftContext(m).isLeader());
  }

  private boolean survivorIsLeader() {
    return SURVIVORS.stream().anyMatch(m -> raft.getRaftContext(m).isLeader());
  }

  private void runOnly(final List<Integer> region, final boolean tick) {
    for (final int m : region) {
      raft.getServerProtocol(m).receiveAll();
      raft.runUntilDone(m);
      if (tick) {
        raft.tickHeartbeatTimeout(m);
        raft.runUntilDone(m);
      }
    }
  }

  private void dropAll(final List<Integer> region) {
    region.forEach(m -> raft.getServerProtocol(m).dropAllMessages());
  }

  private static List<String> members(final RaftContext context) {
    return context.getCluster().getConfiguration().allMembers().stream()
        .map(member -> member.memberId().id())
        .toList();
  }

  private void logState(final String label) {
    for (int m = 0; m < 4; m++) {
      final var c = raft.getRaftContext(m);
      final var last = c.getLog().getLastEntry();
      LOG.info(
          "{}: member {} role={} term={} lastIndex={} lastTerm={} commit={} members={}",
          label,
          m,
          c.getRole(),
          c.getTerm(),
          c.getLog().getLastIndex(),
          last == null ? -1 : last.term(),
          c.getCommitIndex(),
          members(c));
    }
  }
}
