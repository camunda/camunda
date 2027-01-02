/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.roles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.raft.FaultyFlusherConfigurator;
import io.atomix.raft.RaftException.AppendFailureException;
import io.atomix.raft.RaftRule;
import io.atomix.raft.RaftServer.Role;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class RaftLeaderFlushErrorTest {
  @AutoClose("after")
  private RaftRule raftRule;

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldTransitionToFollowerWhenLeaderFailsToFlush(
      final boolean withDataLoss, @TempDir final Path directory) throws Exception {
    // given
    final var failNextFlush = new AtomicBoolean();
    raftRule =
        RaftRule.withBootstrappedNodes(
            3,
            new FaultyFlusherConfigurator(
                1, failNextFlush::get, () -> failNextFlush.set(false), true, withDataLoss));
    raftRule.start(directory);
    final var leader = raftRule.getLeader().orElseThrow();
    assertThat(leader.name()).isEqualTo("1");
    raftRule.appendEntry();
    final var steppedDown = new CompletableFuture<Void>();
    leader.addRoleChangeListener(
        (role, term) -> {
          if (role == Role.FOLLOWER) {
            steppedDown.complete(null);
          }
        });

    // when
    failNextFlush.set(true);
    final var commitListener = raftRule.appendEntryAsync();

    // then
    assertThatThrownBy(() -> commitListener.awaitCommit(Duration.ofSeconds(2)))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(AppendFailureException.class);
    assertThat(failNextFlush).isFalse();
    // The commit error is delivered while the old leader is stopping. Until the transition
    // finishes, awaitNewLeader() can still find that same closing role.
    assertThat(steppedDown).succeedsWithin(Duration.ofSeconds(2));
    raftRule.awaitNewLeader();
    final var finalIndex = raftRule.appendEntry();
    raftRule.awaitSameLogSizeOnAllNodes(finalIndex);
  }
}
