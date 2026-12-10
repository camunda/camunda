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
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.roles.LeaderRole;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RaftHandOffLeadershipTest {
  private static final MemberId LEADER = MemberId.from("2");
  private static final MemberId TARGET = MemberId.from("0");
  private static final MemberId OTHER = MemberId.from("1");

  @TempDir private Path directory;
  private ControllableRaftContexts raft;

  @BeforeEach
  void setup() throws Exception {
    raft = new ControllableRaftContexts(3);
    raft.setup(directory, new Random(1));
    electLeader();
  }

  @AfterEach
  void shutdown() throws IOException {
    raft.shutdown();
  }

  @Test
  void shouldHandLeadershipOverToTarget() {
    // when
    final var result = handOffTo(TARGET);
    runUntil(result);

    // then
    assertThat(result).isCompletedWithValue(LeadershipTransferResult.TRANSFERRED);
    assertThat(context(TARGET).getRole()).isEqualTo(Role.LEADER);
    assertThat(context(LEADER).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldStepDownWhenTargetRejectsTimeoutNow() {
    // given - a member that may not campaign rejects TimeoutNow
    context(TARGET).disallowCampaigning();
    raft.runUntilDone(TARGET);

    // when
    final var result = handOffTo(TARGET);
    runUntil(result);

    // then
    assertThat(result).isCompletedWithValue(LeadershipTransferResult.CAMPAIGNING_DISALLOWED);
    assertThat(context(LEADER).getRole()).isEqualTo(Role.FOLLOWER);
    assertThat(context(TARGET).getRole()).isEqualTo(Role.FOLLOWER);
  }

  @Test
  void shouldStepDownWhenTargetIsNotAMember() {
    // when
    final var result = handOffTo(MemberId.from("unknown"));
    runUntil(result);

    // then
    assertThat(result).isCompletedWithValue(LeadershipTransferResult.NOT_MEMBER);
    assertThat(context(LEADER).getRole()).isEqualTo(Role.FOLLOWER);
  }

  private CompletableFuture<LeadershipTransferResult> handOffTo(final MemberId target) {
    final var result = new CompletableFuture<LeadershipTransferResult>();
    final var leader = context(LEADER);
    leader
        .getThreadContext()
        .execute(
            () ->
                ((LeaderRole) leader.getRaftRole())
                    .handOffTo(target)
                    .whenComplete(
                        (r, e) -> {
                          if (e != null) {
                            result.completeExceptionally(e);
                          } else {
                            result.complete(r);
                          }
                        }));
    raft.runUntilDone(LEADER);
    return result;
  }

  private void runUntil(final CompletableFuture<?> result) {
    for (int i = 0; i < 200 && !result.isDone(); i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
    }
    assertThat(result).isDone();
  }

  private void electLeader() {
    raft.tickElectionTimeout(LEADER);
    for (int i = 0; i < 100 && context(LEADER).getRole() != Role.LEADER; i++) {
      raft.tickHeartbeatTimeout();
      raft.processAllMessage();
      raft.runUntilDone();
    }
    assertThat(context(LEADER).getRole()).isEqualTo(Role.LEADER);
    // let all members catch up, so that the target may win an election
    for (int i = 0; i < 20; i++) {
      raft.tickHeartbeatTimeout(LEADER);
      raft.processAllMessage();
      raft.runUntilDone();
    }
    assertThat(context(OTHER).getRole()).isEqualTo(Role.FOLLOWER);
  }

  private RaftContext context(final MemberId member) {
    return raft.getRaftContext(member);
  }
}
