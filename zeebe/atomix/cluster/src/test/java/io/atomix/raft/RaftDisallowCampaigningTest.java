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
import io.atomix.raft.RaftException.ProtocolException;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.impl.ReconfigurationHelper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * With priority election, member N has priority N + 1, so member 2 is the first to campaign and
 * member 0 the last.
 */
final class RaftDisallowCampaigningTest {
  private static final MemberId HIGHEST_PRIORITY = MemberId.from("2");
  private static final MemberId MIDDLE_PRIORITY = MemberId.from("1");
  private static final MemberId LOWEST_PRIORITY = MemberId.from("0");
  private static final List<MemberId> ALL =
      List.of(HIGHEST_PRIORITY, MIDDLE_PRIORITY, LOWEST_PRIORITY);

  @TempDir private Path directory;
  private ControllableRaftContexts raft;

  @BeforeEach
  void setup() throws Exception {
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1));
  }

  @AfterEach
  void shutdown() throws IOException {
    raft.shutdown();
  }

  @Test
  void shouldCampaignOnElectionTimeoutByDefault() {
    // given - no leader and nothing disallowed

    // when
    tickOnly(LOWEST_PRIORITY, 5);

    // then
    assertThat(context(LOWEST_PRIORITY).getRole()).isIn(Role.CANDIDATE, Role.LEADER);
  }

  @Test
  void shouldNotCampaignOnElectionTimeoutWhenDisallowed() {
    // given
    disallowCampaigning(LOWEST_PRIORITY);
    final var term = context(LOWEST_PRIORITY).getTerm();

    // when
    tickOnly(LOWEST_PRIORITY, 20);

    // then
    assertThat(context(LOWEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(context(LOWEST_PRIORITY).getTerm()).isEqualTo(term);
  }

  @Test
  void shouldRejectTimeoutNowWhenDisallowed() {
    // given
    electLeader(HIGHEST_PRIORITY);
    disallowCampaigning(LOWEST_PRIORITY);
    final var term = context(HIGHEST_PRIORITY).getTerm();

    // when
    raft.transferLeadershipTo(LOWEST_PRIORITY);
    raft.processAllMessage();
    raft.runUntilDone();

    // then
    assertThat(context(LOWEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(context(HIGHEST_PRIORITY).getRole()).isEqualTo(Role.LEADER);
    assertThat(context(HIGHEST_PRIORITY).getTerm()).isEqualTo(term);
  }

  @Test
  void shouldRejectAnointWhenDisallowed() {
    // given
    electLeader(HIGHEST_PRIORITY);
    disallowCampaigning(LOWEST_PRIORITY);
    final var term = context(HIGHEST_PRIORITY).getTerm();

    // when
    final var anointed = new ReconfigurationHelper(context(LOWEST_PRIORITY)).anoint();
    raft.runUntilDone(LOWEST_PRIORITY);
    raft.processAllMessage();
    raft.runUntilDone();

    // then - no transfer was requested from the leader
    assertThat(anointed)
        .failsWithin(Duration.ZERO)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(ProtocolException.class);
    assertThat(context(LOWEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(context(HIGHEST_PRIORITY).getRole()).isEqualTo(Role.LEADER);
    assertThat(context(HIGHEST_PRIORITY).getTerm()).isEqualTo(term);
  }

  @Test
  void shouldNotCampaignWhenDisallowedWhileAnointIsInFlight() {
    // given - the transfer request is sent, but not yet answered by the leader
    electLeader(HIGHEST_PRIORITY);
    final var anointed = new ReconfigurationHelper(context(LOWEST_PRIORITY)).anoint();
    raft.runUntilDone(LOWEST_PRIORITY);

    // when
    disallowCampaigning(LOWEST_PRIORITY);
    for (int i = 0; i < 20 && !anointed.isDone(); i++) {
      raft.processAllMessage();
      raft.runUntilDone();
    }

    // then
    assertThat(anointed)
        .failsWithin(Duration.ZERO)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(ProtocolException.class);
    assertThat(context(LOWEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
    final var newLeader = runUntilLeaderOtherThan(LOWEST_PRIORITY);
    assertThat(context(LOWEST_PRIORITY).getTerm()).isEqualTo(context(newLeader).getTerm());
  }

  @Test
  void shouldFallBackToFollowerWhenDisallowedAsCandidate() {
    // given
    // the others answer the polls, but never get to see the vote requests of the candidate
    for (int i = 0; i < 100 && context(LOWEST_PRIORITY).getRole() != Role.CANDIDATE; i++) {
      raft.tickElectionTimeout(LOWEST_PRIORITY);
      raft.runUntilDone(LOWEST_PRIORITY);
      raft.getServerProtocol(MIDDLE_PRIORITY).receiveAll();
      raft.getServerProtocol(HIGHEST_PRIORITY).receiveAll();
      raft.runUntilDone(MIDDLE_PRIORITY);
      raft.runUntilDone(HIGHEST_PRIORITY);
      raft.getServerProtocol(LOWEST_PRIORITY).receiveAll();
      raft.runUntilDone(LOWEST_PRIORITY);
    }
    assertThat(context(LOWEST_PRIORITY).getRole()).isEqualTo(Role.CANDIDATE);

    // when
    disallowCampaigning(LOWEST_PRIORITY);

    // then
    assertThat(context(LOWEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldNotBeReelectedAfterSteppingDownEvenWithHighestPriority() {
    // given
    electLeader(HIGHEST_PRIORITY);
    disallowCampaigning(HIGHEST_PRIORITY);

    // when
    stepDown(HIGHEST_PRIORITY);
    final var newLeader = runUntilLeaderOtherThan(HIGHEST_PRIORITY);

    // then - the leadership stays with the new leader over many election timeouts
    final var term = context(newLeader).getTerm();
    for (int i = 0; i < 100; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
      assertThat(context(HIGHEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
    }
    assertThat(context(newLeader).getRole()).isEqualTo(Role.LEADER);
    assertThat(context(newLeader).getTerm()).isEqualTo(term);
    assertThat(context(HIGHEST_PRIORITY).getTerm()).isEqualTo(term);
  }

  @Test
  void shouldStillGrantVotesWhenDisallowed() {
    // given - the only way for the middle priority member to win is the vote of the disallowed one
    electLeader(HIGHEST_PRIORITY);
    disallowCampaigning(HIGHEST_PRIORITY);
    stepDown(HIGHEST_PRIORITY);

    // when - the lowest priority member is unreachable
    for (int i = 0; i < 200 && context(MIDDLE_PRIORITY).getRole() != Role.LEADER; i++) {
      for (final var member : List.of(HIGHEST_PRIORITY, MIDDLE_PRIORITY)) {
        raft.tick(member, Duration.ofMillis(500));
        raft.getServerProtocol(member).receiveAll();
        raft.runUntilDone(member);
      }
    }

    // then
    assertThat(context(MIDDLE_PRIORITY).getRole()).isEqualTo(Role.LEADER);
    assertThat(context(HIGHEST_PRIORITY).getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(context(HIGHEST_PRIORITY).getTerm()).isEqualTo(context(MIDDLE_PRIORITY).getTerm());
  }

  private MemberId runUntilLeaderOtherThan(final MemberId excluded) {
    for (int i = 0; i < 200; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
      final var leader =
          ALL.stream().filter(m -> context(m).getRole() == Role.LEADER).findFirst().orElse(null);
      if (leader != null && !leader.equals(excluded)) {
        return leader;
      }
    }
    throw new AssertionError("No leader other than " + excluded + " was elected");
  }

  private void electLeader(final MemberId leader) {
    raft.tickElectionTimeout(leader);
    for (int i = 0; i < 100 && context(leader).getRole() != Role.LEADER; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
    }
    assertThat(context(leader).getRole()).isEqualTo(Role.LEADER);
    raft.assertAtMostOneLeader();
    // let all members catch up, so that all of them consider each other's log up to date
    for (int i = 0; i < 20; i++) {
      raft.tickHeartbeatTimeout(leader);
      raft.processAllMessage();
      raft.runUntilDone();
    }
  }

  private void tickOnly(final MemberId member, final int times) {
    for (int i = 0; i < times; i++) {
      raft.tickElectionTimeout(member);
      // the other members only answer, their own election timers are not ticked
      for (int j = 0; j < 5; j++) {
        raft.processAllMessage();
        raft.runUntilDone();
      }
    }
  }

  private void disallowCampaigning(final MemberId member) {
    final var future = context(member).disallowCampaigning();
    raft.runUntilDone(member);
    assertThat(future).isCompleted();
  }

  private void stepDown(final MemberId member) {
    final var context = context(member);
    context.getThreadContext().execute(() -> context.transition(Role.FOLLOWER));
    raft.runUntilDone(member);
    assertThat(context.getRole()).isEqualTo(Role.FOLLOWER);
  }

  private RaftContext context(final MemberId member) {
    return raft.getRaftContext(member);
  }
}
