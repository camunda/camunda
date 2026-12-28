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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftRule.Configurator;
import io.atomix.raft.RaftServer.Builder;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.storage.log.CoalescedFlusher;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogFlusher;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.zeebe.util.health.FailureListener;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CoalescedFlushTest {
  private final CoalescedFlushConfigurator config = new CoalescedFlushConfigurator();
  private final RaftRule raftRule = RaftRule.withBootstrappedNodes(3, config);

  @BeforeEach
  void startCluster(@TempDir final Path directory) throws Exception {
    raftRule.start(directory);
  }

  @AfterEach
  void stopCluster() {
    raftRule.after();
  }

  @Test
  void shouldWaitForTheLeaderForceAfterQuorumReplication() throws Exception {
    // given - either follower's acknowledgement gives the three-member leader a quorum
    final long committed = raftRule.appendEntry();
    final var leader = raftRule.getLeader().orElseThrow().getContext();
    final var leaderId = leader.getCluster().getLocalMember().memberId();
    final var log = leader.getLog();
    final var quorum =
        CompletableFuture.supplyAsync(
                () -> {
                  final var role = (LeaderRole) leader.getRaftRole();
                  return CompletableFuture.anyOf(
                      raftRule.getMemberIds().stream()
                          .filter(id -> !id.equals(leaderId))
                          .map(id -> role.awaitReplication(id, committed + 1))
                          .toArray(CompletableFuture[]::new));
                },
                leader.getThreadContext())
            .get(5, TimeUnit.SECONDS);

    // when - pause only the leader's disk worker, not replication or follower persistence
    final var resume = new CompletableFuture<Void>();
    config.flushContexts.get(leaderId).execute(resume::join);
    final RaftRule.TestAppendListener client;
    try {
      client = raftRule.appendEntryAsync();
      assertThat(quorum).succeedsWithin(Duration.ofSeconds(5));
      assertThatThrownBy(() -> client.awaitCommit(Duration.ofMillis(100)))
          .isInstanceOf(TimeoutException.class);
      assertThat(log.getLastFlushedIndex()).isEqualTo(committed);
      assertThat(log.getCommitIndex()).isEqualTo(committed);
    } finally {
      resume.complete(null);
    }

    // then - the same append completes only once its local force succeeds
    assertThat(client.awaitCommit()).isEqualTo(committed + 1);
    assertThat(log.getLastFlushedIndex()).isEqualTo(committed + 1);
    assertThat(log.getCommitIndex()).isEqualTo(committed + 1);
  }

  @Test
  void shouldHandleAnUncaughtFlushErrorOnTheRaftThread() throws Exception {
    // given
    final var follower = raftRule.getFollower().orElseThrow();
    final var context = follower.getContext();
    final var onFailure = new CompletableFuture<ThreadContext>();
    final var listener = mock(FailureListener.class);
    doAnswer(
            ignored -> {
              onFailure.complete(ThreadContext.currentContext());
              return null;
            })
        .when(listener)
        .onFailure(any());
    follower.addFailureListener(listener);

    // when
    config
        .flushContexts
        .get(follower.cluster().getLocalMember().memberId())
        .execute(
            () -> {
              throw new AssertionError("injected flush error");
            });

    // then
    assertThat(onFailure.get(10, TimeUnit.SECONDS)).isSameAs(context.getThreadContext());
    assertThat(follower.getRole()).isEqualTo(RaftServer.Role.INACTIVE);
  }

  @Test
  void shouldPreserveReplicatedSegmentsAcrossLeaderRestart() throws Exception {
    // given - RaftRule appends 1 KiB entries to 10 KiB segments
    final var beforeRestart = assertReplicatedLog(raftRule.appendEntries(16));
    for (final var server : raftRule.getServers()) {
      final var segments =
          server.getContext().getTailSegments(1).get(30, TimeUnit.SECONDS).segmentPaths();
      assertThat(segments)
          .as("member %s appended across multiple segments", server.name())
          .hasSizeGreaterThan(1);
    }

    // when
    raftRule.restartLeader();
    raftRule.awaitNewLeader();
    final var lastIndex = raftRule.appendEntries(16);

    // then
    final var afterRestart = assertReplicatedLog(lastIndex);
    assertThat(afterRestart.subList(0, beforeRestart.size())).isEqualTo(beforeRestart);
  }

  private List<IndexedRaftLogEntry> assertReplicatedLog(final long lastIndex) {
    raftRule.awaitSameLogSizeOnAllNodes(lastIndex);
    final var logs = raftRule.getMemberLogs().values();
    assertThat(logs).hasSize(3);
    final var entries = logs.iterator().next();
    assertThat(logs).containsOnly(entries);
    assertThat(entries.getLast().index()).isEqualTo(lastIndex);
    return entries;
  }

  private static final class CoalescedFlushConfigurator implements Configurator {

    private final ConcurrentHashMap<MemberId, ThreadContext> flushContexts =
        new ConcurrentHashMap<>();

    @Override
    public Optional<RaftLogFlusher.Factory> flusherFactory(final MemberId id) {
      return Optional.of(
          threadFactory -> {
            final var context = threadFactory.createContext();
            flushContexts.put(id, context);
            return new CoalescedFlusher(context);
          });
    }

    @Override
    public void configure(final MemberId id, final Builder builder) {
      // Allow for real fsyncs delaying heartbeat acknowledgements on loaded CI runners.
      final var partitionConfig =
          new RaftPartitionConfig()
              .setElectionTimeout(Duration.ofSeconds(5))
              .setHeartbeatInterval(Duration.ofMillis(250));
      partitionConfig.setMaxQuorumResponseTimeout(Duration.ofSeconds(15));
      builder.withPartitionConfig(partitionConfig);
    }
  }
}
